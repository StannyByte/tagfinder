"""Synthetic-only tests for the official Tone catalogue and downloader."""
import asyncio
import json
import os
import stat
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

from yarl import URL

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
import owner_ringtone_catalog as ringtones
from tile_legacy_compat.exceptions import TileCloudError

URL_A = "https://assets.ctfassets.net/synthetic-space/asset-a/tone-a.tsong"
URL_B = "https://assets.ctfassets.net/synthetic-space/asset-b/tone-b.tsong"


def asset(url=URL_A, content_type="audio/tsong", **overrides):
    value = {
        "uuid": "synthetic-asset",
        "content_type": content_type,
        "url": url,
        "width": 1,
        "height": 1,
        "density": "xhdpi",
        "aspect_ratio": "1:1",
        "platform": "android",
    }
    value.update(overrides)
    return value


def song(ident=7, name="Synthetic tone", fw_asset=None):
    return {
        "id": ident,
        "name": name,
        "fw_asset": asset() if fw_asset is None else fw_asset,
        "audio_asset": asset(URL_B, "audio/mpeg"),
    }


def product(code="GEN2", songs=None, capabilities=None):
    return {
        "code": code,
        "songs": [7] if songs is None else songs,
        "capabilities": (
            {"can_program_songs": True} if capabilities is None else capabilities
        ),
        "display_name": "discarded display name",
    }


def payload(**overrides):
    value = {
        "last_modified_timestamp": 123,
        "songs": [song()],
        "products": [product()],
        "unrelated": "discarded",
    }
    value.update(overrides)
    return value


class FakeResponse:
    def __init__(self, status=200, body=b"", headers=None, chunks=None):
        self.status = status
        self.headers = {} if headers is None else headers
        self._chunks = [body] if chunks is None else chunks

        async def iter_chunked(_size):
            for chunk in self._chunks:
                yield chunk

        self.content = SimpleNamespace(iter_chunked=iter_chunked)

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_args):
        return False


class FakeSession:
    def __init__(self, handler, calls, init_kwargs):
        self._handler = handler
        self._calls = calls
        self._init_kwargs = init_kwargs

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_args):
        return False

    def request(self, method, url, **kwargs):
        self._calls.append((method, url, kwargs))
        return self._handler(method, url, kwargs)


def session_factory(handler, calls, init_kwargs):
    def factory(**kwargs):
        init_kwargs.append(kwargs)
        return FakeSession(handler, calls, init_kwargs)

    return factory


def envelope(result, result_code=0):
    return json.dumps({"result_code": result_code, "result": result}).encode()


class CatalogueParsingTests(unittest.TestCase):
    def test_parses_minimised_catalogue_and_lowercase_capability(self):
        parsed = ringtones.parse_catalogue(payload())
        self.assertEqual(
            parsed,
            {
                "lastModifiedTimestamp": 123,
                "songs": [
                    {
                        "id": 7,
                        "name": "Synthetic tone",
                        "fwAsset": {"url": URL_A, "contentType": "audio/tsong"},
                    }
                ],
                "products": [
                    {"code": "GEN2", "songIds": [7], "canProgramSongs": True}
                ],
            },
        )
        # The legacy/preview asset and unrelated provider fields are discarded.
        self.assertNotIn("audioAsset", json.dumps(parsed))
        self.assertNotIn("unrelated", json.dumps(parsed))
        self.assertNotIn("discarded display name", json.dumps(parsed))

    def test_capabilities_require_lowercase_keys_and_bool_values(self):
        no_capability = ringtones.parse_catalogue(
            payload(products=[{"code": "GEN2", "songs": [7], "capabilities": None}])
        )
        self.assertFalse(no_capability["products"][0]["canProgramSongs"])
        missing = ringtones.parse_catalogue(
            payload(products=[{"code": "GEN2", "songs": [7]}])
        )
        self.assertFalse(missing["products"][0]["canProgramSongs"])
        for capabilities in [
            {"CAN_PROGRAM_SONGS": True},
            {"Can_Program_Songs": True},
            {"can_program_songs": 1},
            {"can_program_songs": "true"},
            {"can_program_songs": None},
            {"can_program_songs": True, "Bad-Key": False},
            [],
        ]:
            with self.subTest(capabilities=capabilities):
                with self.assertRaises(TileCloudError):
                    ringtones.parse_catalogue(payload(products=[
                        product(capabilities=capabilities)
                    ]))

    def test_malformed_catalogue_and_song_values_are_rejected(self):
        bad_payloads = [
            None,
            [],
            payload(last_modified_timestamp=-1),
            payload(last_modified_timestamp=True),
            payload(songs="bad"),
            payload(products="bad"),
            payload(songs=[song(), song()]),
            payload(songs=[song(ident=True)]),
            payload(songs=[song(ident=-1)]),
            payload(songs=[song(ident="7")]),
            payload(songs=[song(name="")]),
            payload(songs=[song(name="   ")]),
            payload(songs=[song(name="bad\x00name")]),
            payload(songs=[song(name="x" * (ringtones.MAX_NAME + 1))]),
            payload(songs=[{"id": 7, "name": "x", "fw_asset": None}]),
            payload(songs=[{"id": 7, "name": "x", "fw_asset": []}]),
            payload(songs=[song(fw_asset=asset(content_type=None))]),
            payload(songs=[song(fw_asset=asset(content_type=""))]),
            payload(songs=[song(fw_asset=asset(content_type="not-a-media-type"))]),
            payload(songs=[song(fw_asset=asset(content_type=123))]),
            payload(songs=[song()] * (ringtones.MAX_SONGS + 1)),
            payload(products=[product(code="")]),
            payload(products=[product(code="GEN2"), product(code="GEN2")]),
            payload(products=[product(code="bad\x00")]),
            payload(products=[product(songs="7")]),
            payload(products=[product(songs=[True])]),
            payload(products=[product(songs=[-1])]),
            payload(products=[product(songs=["7"])]),
            payload(products=[product()] * (ringtones.MAX_PRODUCTS + 1)),
        ]
        for bad in bad_payloads:
            with self.subTest(bad=repr(bad)[:120]):
                with self.assertRaises(TileCloudError):
                    ringtones.parse_catalogue(bad)

    def test_fw_asset_url_must_be_https_expected_host_without_userinfo(self):
        for bad_url in [
            None,
            "",
            "http://assets.ctfassets.net/synthetic-space/asset/tone.tsong",
            "https://evil.example/synthetic-space/asset/tone.tsong",
            "https://assets.ctfassets.net.evil.example/asset/tone.tsong",
            "https://user@assets.ctfassets.net/asset/tone.tsong",
            "https://user:pass@assets.ctfassets.net/asset/tone.tsong",
            "https://assets.ctfassets.net:8443/asset/tone.tsong",
            "https://assets.ctfassets.net",
            "https://assets.ctfassets.net/",
            "https://assets.ctfassets.net/asset with space",
            "https://assets.ctfassets.net/asset\nline",
            "https://assets.ctfassets.net/asset\\evil",
            "https://assets.ctfassets.net/" + "a" * ringtones.MAX_ASSET_URL,
        ]:
            with self.subTest(url=bad_url):
                with self.assertRaises(TileCloudError):
                    ringtones.parse_catalogue(payload(songs=[
                        song(fw_asset=asset(url=bad_url))
                    ]))

    def test_product_song_references_are_validated_and_unknowns_dropped(self):
        parsed = ringtones.parse_catalogue(payload(
            products=[product(songs=[7, 7, 999, 7])],
        ))
        self.assertEqual(parsed["products"][0]["songIds"], [7])


class EligibilityTests(unittest.TestCase):
    def setUp(self):
        self.catalogue = ringtones.parse_catalogue(payload(
            songs=[song(1), song(2), song(3), song(4)],
            products=[
                product("GEN2", [1, 2, 999]),
                product("GEN3", [2, 3]),
                product("OLD", [1, 2, 3, 4], {"can_program_songs": False}),
                {"code": "NO_CAP", "songs": [2], "capabilities": None},
            ],
        ))

    def test_product_filtering_uses_lowercase_capability(self):
        self.assertEqual(
            [row["id"] for row in ringtones.eligible_songs(self.catalogue, "GEN2")],
            [1, 2],
        )
        self.assertEqual(
            [row["id"] for row in ringtones.eligible_songs(self.catalogue, "GEN3")],
            [2, 3],
        )
        self.assertEqual(ringtones.eligible_songs(self.catalogue, "OLD"), [])
        self.assertEqual(ringtones.eligible_songs(self.catalogue, "NO_CAP"), [])
        self.assertEqual(ringtones.eligible_songs(self.catalogue, "MISSING"), [])

    def test_conservative_intersection_when_product_code_unavailable(self):
        self.assertEqual(ringtones.programmable_song_intersection(self.catalogue), [2])
        self.assertEqual(
            [row["id"] for row in ringtones.eligible_songs(self.catalogue, None)],
            [2],
        )
        self.assertEqual(
            [row["id"] for row in ringtones.eligible_songs(self.catalogue, "   ")],
            [2],
        )
        with self.assertRaises(TileCloudError):
            ringtones.eligible_songs(self.catalogue, 123)

    def test_no_programmable_products_has_empty_intersection(self):
        catalogue = ringtones.parse_catalogue(payload(
            products=[product("OLD", [7], {"can_program_songs": False})]
        ))
        self.assertEqual(ringtones.programmable_song_intersection(catalogue), [])
        self.assertEqual(ringtones.eligible_songs(catalogue, None), [])


class CatalogueFetchTests(unittest.TestCase):
    def test_fetch_uses_only_legacy_headers_and_bounded_no_redirect_get(self):
        calls = []
        init_kwargs = []

        def handler(method, url, kwargs):
            return FakeResponse(body=envelope(payload()))

        with patch.object(
            ringtones.aiohttp,
            "ClientSession",
            side_effect=session_factory(handler, calls, init_kwargs),
        ), patch.object(ringtones.aiohttp, "TCPConnector"):
            result = asyncio.run(ringtones.fetch_catalogue())

        self.assertEqual(result["songs"][0]["id"], 7)
        self.assertEqual(len(calls), 1)
        method, url, kwargs = calls[0]
        self.assertEqual(method, "get")
        self.assertEqual(url, "https://production.tile-api.com/api/v1/products")
        self.assertIs(kwargs["allow_redirects"], False)
        self.assertEqual(
            kwargs["params"],
            {
                "last_modified_timestamp": "0",
                "locale": "en-GB",
                "image_density": "xxhdpi",
                "unpublished": "false",
            },
        )
        self.assertEqual(
            set(kwargs["headers"]),
            {
                "User-Agent",
                "tile_api_version",
                "tile_app_id",
                "tile_app_version",
                "tile_client_uuid",
            },
        )
        for forbidden in ("Cookie", "Authorization", "tile_request_signature",
                          "tile_request_timestamp"):
            self.assertNotIn(forbidden, kwargs["headers"])
        # UUID style client identity, fresh per request, not a secret.
        self.assertEqual(len(kwargs["headers"]["tile_client_uuid"]), 36)
        self.assertIs(init_kwargs[0]["trust_env"], False)
        self.assertIsInstance(init_kwargs[0]["cookie_jar"], ringtones.aiohttp.DummyCookieJar)
        self.assertEqual(len(init_kwargs[0]["trace_configs"]), 1)

    def test_fetch_rejections_size_and_envelope_are_generic(self):
        def run(response):
            calls = []
            init_kwargs = []
            with patch.object(
                ringtones.aiohttp,
                "ClientSession",
                side_effect=session_factory(
                    lambda *_args: response, calls, init_kwargs
                ),
            ), patch.object(ringtones.aiohttp, "TCPConnector"):
                with self.assertRaises(TileCloudError):
                    asyncio.run(ringtones.fetch_catalogue())

        for status in (302, 401, 403, 500):
            run(FakeResponse(status=status, body=envelope(payload())))
        run(FakeResponse(body=envelope(payload(), result_code=1)))
        run(FakeResponse(body=b"not json"))
        run(FakeResponse(body=json.dumps({"result_code": 0}).encode()))
        with patch.object(ringtones, "MAX_CATALOG_BYTES", 16):
            run(FakeResponse(body=envelope(payload())))

    def test_wrapper_returns_generic_status_without_exception_detail(self):
        parsed = ringtones.parse_catalogue(payload())
        with patch.object(
            ringtones, "fetch_catalogue", AsyncMock(return_value=parsed)
        ):
            raw = ringtones.refresh_catalogue()
        self.assertEqual(json.loads(raw)["status"], "ok")
        self.assertEqual(json.loads(raw)["catalogue"]["songs"][0]["id"], 7)
        with patch.object(
            ringtones,
            "fetch_catalogue",
            AsyncMock(side_effect=RuntimeError("https://secret.example/tone")),
        ):
            raw = ringtones.refresh_catalogue()
        self.assertEqual(raw, '{"status":"unavailable"}')


class DownloaderTests(unittest.TestCase):
    def setUp(self):
        self.catalogue = ringtones.parse_catalogue(payload())
        self.tempdir = tempfile.TemporaryDirectory()
        self.cache_dir = self.tempdir.name

    def tearDown(self):
        self.tempdir.cleanup()

    def _run_download(self, response, *, product_code="GEN2", song_id=7):
        calls = []
        init_kwargs = []

        def handler(method, url, kwargs):
            return response

        with patch.object(
            ringtones.aiohttp,
            "ClientSession",
            side_effect=session_factory(handler, calls, init_kwargs),
        ), patch.object(ringtones.aiohttp, "TCPConnector"):
            result = asyncio.run(
                ringtones.download_song_for_product(
                    self.catalogue, product_code, song_id, self.cache_dir
                )
            )
        return result, calls, init_kwargs

    def test_download_writes_only_synthetic_bytes_into_private_cache(self):
        synthetic = b"synthetic-tsong-bytes-not-real-audio"
        response = FakeResponse(
            headers={
                "Content-Type": "audio/tsong; charset=binary",
                "Content-Length": str(len(synthetic)),
            },
            chunks=[synthetic[:5], synthetic[5:12], synthetic[12:]],
        )
        result, calls, init_kwargs = self._run_download(response)
        asset_dir = os.path.join(os.path.realpath(self.cache_dir), "ringtone-assets")
        expected = os.path.join(asset_dir, "fw-7.tsong")
        self.assertEqual(result, {"songId": 7, "path": expected, "bytes": len(synthetic)})
        self.assertEqual(Path(expected).read_bytes(), synthetic)
        self.assertEqual(stat.S_IMODE(os.stat(expected).st_mode), 0o600)
        self.assertEqual(
            {row.name for row in Path(asset_dir).iterdir()}, {"fw-7.tsong"}
        )
        # No song name, source URL or asset content in the returned envelope.
        encoded = json.dumps(result)
        self.assertNotIn("Synthetic tone", encoded)
        self.assertNotIn(URL_A, encoded)
        self.assertNotIn("synthetic-tsong-bytes", encoded)

        self.assertEqual(len(calls), 1)
        method, url, kwargs = calls[0]
        self.assertEqual(method, "get")
        self.assertEqual(url, URL_A)
        self.assertIs(kwargs["allow_redirects"], False)
        self.assertEqual(kwargs["headers"], {"Accept": "audio/tsong"})
        self.assertNotIn("Cookie", kwargs["headers"])
        self.assertNotIn("Authorization", kwargs["headers"])
        self.assertFalse(any(k.startswith("tile_") for k in kwargs["headers"]))
        self.assertIs(init_kwargs[0]["trust_env"], False)
        self.assertIsInstance(init_kwargs[0]["cookie_jar"], ringtones.aiohttp.DummyCookieJar)
        self.assertEqual(len(init_kwargs[0]["trace_configs"]), 1)

    def test_ineligible_or_unknown_song_never_opens_network(self):
        unsupported = ringtones.parse_catalogue(payload(
            products=[product(capabilities={"can_program_songs": False})]
        ))
        with patch.object(
            ringtones.aiohttp, "ClientSession", side_effect=AssertionError("network")
        ):
            for catalogue, code, song_id in [
                (self.catalogue, "MISSING", 7),
                (self.catalogue, "GEN2", 8),
                (unsupported, "GEN2", 7),
                (self.catalogue, "GEN2", True),
            ]:
                with self.subTest(code=code, song_id=song_id):
                    with self.assertRaises(TileCloudError):
                        asyncio.run(ringtones.download_song_for_product(
                            catalogue, code, song_id, self.cache_dir
                        ))

    def test_downloader_url_and_metadata_guards_run_before_network(self):
        bad_assets = [
            None,
            [],
            {"url": "http://assets.ctfassets.net/a/t.tsong", "contentType": "audio/tsong"},
            {"url": "https://evil.example/a/t.tsong", "contentType": "audio/tsong"},
            {"url": "https://assets.ctfassets.net.evil.example/a/t.tsong", "contentType": "audio/tsong"},
            {"url": "https://user@assets.ctfassets.net/a/t.tsong", "contentType": "audio/tsong"},
            {"url": "https://assets.ctfassets.net:8443/a/t.tsong", "contentType": "audio/tsong"},
            {"url": URL_A, "contentType": "text/html"},
            {"url": URL_A, "contentType": "audio/mpeg"},
            {"url": URL_A, "contentType": None},
            {"url": URL_A},
        ]
        with patch.object(
            ringtones.aiohttp, "ClientSession", side_effect=AssertionError("network")
        ):
            for bad in bad_assets:
                with self.subTest(asset=repr(bad)[:100]):
                    with self.assertRaises(TileCloudError):
                        asyncio.run(ringtones.download_asset(bad, self.cache_dir))

    def test_response_content_type_is_required_to_be_audio_tsong(self):
        for header in [
            None,
            {},
            {"Content-Type": "text/html"},
            {"Content-Type": "audio/mpeg"},
            {"Content-Type": "application/octet-stream; audio/tsong"},
            {"content-type": "audio/tsong", "Content-Length": "bad"},
        ]:
            with self.subTest(header=header):
                response = FakeResponse(
                    headers=header,
                    chunks=[b"synthetic"],
                )
                with self.assertRaises(TileCloudError):
                    self._run_download(response)
                asset_dir = Path(self.cache_dir) / "ringtone-assets"
                self.assertEqual(list(asset_dir.iterdir()), [])

    def test_size_caps_include_declared_length_actual_stream_and_empty(self):
        with patch.object(ringtones, "MAX_DOWNLOAD_BYTES", 16):
            oversized_cases = [
                FakeResponse(
                    headers={
                        "Content-Type": "audio/tsong",
                        "Content-Length": "17",
                    },
                    chunks=[],
                ),
                FakeResponse(
                    headers={"Content-Type": "audio/tsong"},
                    chunks=[b"a" * 9, b"b" * 8],
                ),
                FakeResponse(
                    headers={"Content-Type": "audio/tsong"},
                    chunks=[b""],
                ),
            ]
            for response in oversized_cases:
                with self.subTest(headers=response.headers):
                    with self.assertRaises(TileCloudError):
                        self._run_download(response)
                    asset_dir = Path(self.cache_dir) / "ringtone-assets"
                    self.assertEqual(list(asset_dir.iterdir()), [])

    def test_redirect_and_cache_directory_guards(self):
        with self.assertRaises(TileCloudError):
            self._run_download(FakeResponse(status=302, headers={
                "Location": "https://evil.example/a"
            }))
        with patch.object(
            ringtones.aiohttp, "ClientSession", side_effect=AssertionError("network")
        ):
            for bad_cache in [None, "", "relative/cache", "/nonexistent/cache"]:
                with self.subTest(cache=bad_cache):
                    with self.assertRaises(TileCloudError):
                        asyncio.run(ringtones.download_asset(
                            {"url": URL_A, "contentType": "audio/tsong"}, bad_cache
                        ))
            # A symlink in the cache must not redirect writes outside it.
            outside = tempfile.TemporaryDirectory()
            self.addCleanup(outside.cleanup)
            linked = Path(self.cache_dir) / "ringtone-assets"
            if linked.is_dir() and not linked.is_symlink():
                linked.rmdir()
            linked.symlink_to(outside.name, target_is_directory=True)
            with self.assertRaises(TileCloudError):
                asyncio.run(ringtones.download_asset(
                    {"url": URL_A, "contentType": "audio/tsong"}, self.cache_dir
                ))
            self.assertEqual(list(Path(outside.name).iterdir()), [])

    def test_kotlin_wrapper_returns_ok_or_generic_unavailable(self):
        synthetic = b"synthetic"
        response = FakeResponse(
            headers={"Content-Type": "audio/tsong"},
            chunks=[synthetic],
        )
        calls = []
        init_kwargs = []
        with patch.object(
            ringtones.aiohttp,
            "ClientSession",
            side_effect=session_factory(
                lambda *_args: response, calls, init_kwargs
            ),
        ), patch.object(ringtones.aiohttp, "TCPConnector"):
            raw = ringtones.download_ringtone_asset(
                json.dumps(self.catalogue), "GEN2", 7, self.cache_dir
            )
        value = json.loads(raw)
        self.assertEqual(value["status"], "ok")
        self.assertEqual(value["songId"], 7)
        self.assertEqual(value["bytes"], len(synthetic))
        self.assertEqual(Path(value["path"]).read_bytes(), synthetic)
        self.assertNotIn(URL_A, raw)
        self.assertNotIn("Synthetic tone", raw)

        with patch.object(
            ringtones, "download_song_for_product",
            AsyncMock(side_effect=RuntimeError("https://secret.example")),
        ):
            raw = ringtones.download_ringtone_asset(
                json.dumps(self.catalogue), "GEN2", 7, self.cache_dir
            )
        self.assertEqual(raw, '{"status":"unavailable"}')
        self.assertEqual(
            ringtones.download_ringtone_asset("not json", "GEN2", 7, self.cache_dir),
            '{"status":"unavailable"}',
        )

    def test_asset_origin_trace_and_redirect_denial(self):
        asyncio.run(ringtones._asset_origin_check(
            None, None, SimpleNamespace(url=URL(URL_A))
        ))
        for bad in [
            "http://assets.ctfassets.net/a/t.tsong",
            "https://evil.example/a/t.tsong",
            "https://assets.ctfassets.net:8443/a/t.tsong",
            "https://user@assets.ctfassets.net/a/t.tsong",
        ]:
            with self.subTest(url=bad):
                with self.assertRaises(TileCloudError):
                    asyncio.run(ringtones._asset_origin_check(
                        None, None, SimpleNamespace(url=URL(bad))
                    ))
        with self.assertRaises(TileCloudError):
            asyncio.run(ringtones._deny_redirect(None, None, None))


if __name__ == "__main__":
    unittest.main()
