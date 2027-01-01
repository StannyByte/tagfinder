"""Synthetic account inventory/ownership policy tests. Never connect to Tile."""
import asyncio
import base64
import json
from pathlib import Path
from types import SimpleNamespace
import sys
import unittest
from unittest.mock import AsyncMock, patch
from yarl import URL

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
import owner_account as app
from tile_legacy_compat.exceptions import TileCloudAuthenticationError, TileCloudError

SUBJECT = "00000000-0000-4000-8000-000000000001"
OTHER = "00000000-0000-4000-8000-000000000002"
OWNER = "0011223344556677"
SHARED = "0011223344556688"
UNKNOWN = "0011223344556699"
NO_KEY = "00112233445566aa"
KEY = base64.b64encode(bytes(range(16))).decode()


def detail(ident, owner, **extra):
    return dict(tile_uuid=ident, owner_user_uuid=owner, tile_type="TILE",
                name="Example tracker", auth_key=KEY, **extra)


class OwnerAccountTests(unittest.TestCase):
    def test_owner_uuid_must_match_authenticated_subject_not_nested_observation(self):
        row = app.inventory_row(OWNER, [OWNER], SUBJECT.upper(),
                                detail(OWNER.upper(), SUBJECT, last_tile_state={"owned": False}))
        self.assertEqual(row, {"id": OWNER, "title": "Example tracker", "role": "owner", "authKey": KEY})

    def test_shared_and_unknown_roles_never_export_grants(self):
        for provider_row, expected in [
            (detail(SHARED, OTHER), "shared"),
            (detail(SHARED, OTHER, owned=False), "shared"),
            (detail(SHARED, OTHER, owned=True), "unknown"),
            (detail(SHARED, None), "unknown"),
            (detail(SHARED, SUBJECT, owned=False), "unknown"),
            (detail(SHARED, "malformed"), "unknown"),
        ]:
            row = app.inventory_row(SHARED, [SHARED], SUBJECT, provider_row)
            self.assertEqual(row["role"], expected)
            self.assertNotIn("authKey", row)
            self.assertNotIn("owner_user_uuid", row)
            self.assertNotIn("user_uuid", row)
        row = app.inventory_row(OWNER, [OWNER], None, detail(OWNER, SUBJECT))
        self.assertEqual(row["role"], "unknown")
        self.assertNotIn("authKey", row)

    def test_membership_loss_and_identity_mismatch_reject_even_matching_owner_and_valid_key(self):
        self.assertIsNone(app.inventory_row(OWNER, [], SUBJECT, detail(OWNER, SUBJECT)))
        self.assertIsNone(app.inventory_row(OWNER, [OWNER], SUBJECT, detail(SHARED, SUBJECT)))
        self.assertIsNone(app.inventory_row(OWNER, [OWNER], SUBJECT, None))
        self.assertIsNone(app.inventory_row(OWNER, [OWNER], SUBJECT,
                                            dict(detail(OWNER, SUBJECT), tile_type="PHONE")))
        self.assertIsNone(app.inventory_row("../unrelated", ["../unrelated"], SUBJECT, detail(OWNER, SUBJECT)))

    def test_unsupported_owner_key_is_read_only_metadata(self):
        for key in ["not a key", None, base64.b64encode(bytes(15)).decode()]:
            row = app.inventory_row(OWNER,[OWNER],SUBJECT,dict(detail(OWNER,SUBJECT),auth_key=key))
            self.assertEqual(row["role"], "owner")
            self.assertNotIn("authKey", row)

    def test_subject_schema_and_inventory_bounds_are_strict(self):
        self.assertEqual(app.authenticated_subject({"user": {"user_uuid": SUBJECT}}), SUBJECT)
        for invalid in (None, {"user_uuid": SUBJECT}, {"user": {"user_uuid": "x"}}, {"user": []}):
            self.assertIsNone(app.authenticated_subject(invalid))
        self.assertEqual(app.inventory_ids([{"tile_id": OWNER}, {"tile_id": "bad"}]),[OWNER])
        for rows in [[{"tile_id": OWNER},{"tile_id": OWNER.upper()}], [{}]*65, {"tile_id":OWNER}]:
            with self.assertRaises(TileCloudError):
                app.inventory_ids(rows)

    def test_normal_login_and_only_current_member_details_no_share_mutations(self):
        calls = []
        async def request(method, endpoint, **kwargs):
            calls.append((method,endpoint))
            if method == "put":
                return {}
            if method == "post":
                return {"user": {"user_uuid": SUBJECT}}
            if endpoint == "tiles/tile_states":
                return [{"tile_id": x} for x in [OWNER,SHARED,UNKNOWN,NO_KEY]]
            if endpoint == f"tiles/{OWNER}":
                return detail(OWNER,SUBJECT)
            if endpoint == f"tiles/{SHARED}":
                return detail(SHARED,OTHER)
            if endpoint == f"tiles/{UNKNOWN}":
                return detail(UNKNOWN,None)
            if endpoint == f"tiles/{NO_KEY}":
                return None # provider revoked/rejected detail
            raise AssertionError("Unexpected requested member")
        rows = asyncio.run(app._inventory(request,"synthetic-client","synthetic@example.invalid","not-real"))
        self.assertCountEqual(calls, [
            ("put","clients/synthetic-client"),
            ("post","clients/synthetic-client/sessions"),
            ("get","tiles/tile_states"),
            ("get",f"tiles/{OWNER}"), ("get",f"tiles/{SHARED}"),
            ("get",f"tiles/{UNKNOWN}"), ("get",f"tiles/{NO_KEY}")
        ])
        self.assertEqual([r["role"] for r in rows], ["owner","shared","unknown"])
        self.assertEqual(sum("authKey" in r for r in rows), 1)
        encoded=json.dumps(rows)
        self.assertNotIn(SUBJECT, encoded)
        self.assertNotIn(OTHER, encoded)
        self.assertNotIn("synthetic@example.invalid", encoded)

    def test_adapter_entry_point_isolated_session_and_read_only_policy(self):
        calls = []
        class Response:
            def __init__(self, result, status=200):
                self.status = status
                payload = json.dumps({"result_code":0,"result":result}).encode()
                async def chunks(_size):
                    yield payload
                self.content = SimpleNamespace(iter_chunked=chunks)
            async def __aenter__(self): return self
            async def __aexit__(self, *_): pass
        class Session:
            async def __aenter__(self): return self
            async def __aexit__(self, *_): pass
            def request(inner, method, url, **kwargs):
                self.assertTrue(url.startswith(app.API_URL+"/"))
                self.assertFalse(kwargs["allow_redirects"])
                calls.append((method,url.removeprefix(app.API_URL+"/"),kwargs["headers"]["tile_client_uuid"]))
                if method=="put": return Response({})
                if method=="post": return Response({"user":{"user_uuid":SUBJECT}})
                if url.endswith("tiles/tile_states"): return Response([{"tile_id":OWNER},{"tile_id":SHARED}])
                if url.endswith(OWNER): return Response(detail(OWNER,SUBJECT))
                if url.endswith(SHARED): return Response(detail(SHARED,OTHER))
                self.fail("Unexpected request")
        with patch.object(app.aiohttp,"ClientSession",side_effect=lambda **_kw:Session()) as factory, patch.object(app.aiohttp,"TCPConnector"):
            first=json.loads(app.discover_owner_tiles("synthetic@example.invalid","not-real"))
            second=json.loads(app.discover_owner_tiles("synthetic@example.invalid","not-real"))
        self.assertEqual(first,second)
        self.assertEqual(first["status"],"ok")
        self.assertEqual([row["role"] for row in first["collars"]],["owner","shared"])
        self.assertNotIn("authKey",first["collars"][1])
        self.assertEqual(factory.call_count,2)
        self.assertTrue(all(not call.kwargs["trust_env"] for call in factory.call_args_list))
        self.assertEqual(len({c[2] for c in calls}),2)
        self.assertEqual([c[0] for c in calls],["put","post","get","get","get"]*2)

    def test_expiry_redirect_and_provider_denial_do_not_export_a_key(self):
        def entry(status):
            calls=[]
            class Response:
                def __init__(self):
                    self.status=status
                async def __aenter__(self): return self
                async def __aexit__(self,*_): pass
                @property
                def content(self):
                    raise AssertionError("Do not read rejected response bodies")
            class Session:
                async def __aenter__(self): return self
                async def __aexit__(self,*_): pass
                def request(self,method,url,**kwargs):
                    calls.append((method,url))
                    return Response()
            with patch.object(app.aiohttp,"ClientSession",return_value=Session()),patch.object(app.aiohttp,"TCPConnector"):
                result=json.loads(app.discover_owner_tiles("synthetic@example.invalid","not-real"))
            self.assertEqual(len(calls),1)
            return result
        for status in (401,403,419):
            self.assertEqual(entry(status),{"status":"invalid_auth"})
        for status in (302,412,503):
            self.assertEqual(entry(status),{"status":"unavailable"})

    def test_rejected_credentials_and_redirect_are_generic(self):
        with patch.object(app, "_login", AsyncMock(side_effect=TileCloudAuthenticationError("sensitive upstream body"))):
            self.assertEqual(app.discover_owner_tiles("synthetic@example.invalid","not-real"), '{"status":"invalid_auth"}')
        with patch.object(app, "_login", AsyncMock(side_effect=TileCloudError("sensitive upstream body"))):
            self.assertEqual(app.discover_owner_tiles("synthetic@example.invalid","not-real"), '{"status":"unavailable"}')
        with self.assertRaises(TileCloudError):
            asyncio.run(app._deny_redirect(None,None,None))

    def test_origin_is_fixed(self):
        asyncio.run(app._origin_check(None,None,SimpleNamespace(url=URL("https://production.tile-api.com/api/v1/clients"))))
        for url in ["https://elsewhere.invalid","http://production.tile-api.com","https://production.tile-api.com:8443","https://user@production.tile-api.com"]:
            with self.assertRaises(TileCloudError):
                asyncio.run(app._origin_check(None,None,SimpleNamespace(url=URL(url))))


if __name__ == "__main__":
    unittest.main()
