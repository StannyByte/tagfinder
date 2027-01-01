"""No-network tests against the pinned cloud login adapter."""
import asyncio
from types import SimpleNamespace
import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch
import base64
from yarl import URL

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
import owner_account as app
from tile_legacy_compat.exceptions import TileCloudAuthenticationError, TileCloudError


class OwnerAccountTests(unittest.TestCase):
    def test_synthetic_owners_validated_only(self):
        records = [
            SimpleNamespace(tile_id="0011223344556677",name="Demo",auth_key=base64.b64encode(bytes(16)).decode()),
            SimpleNamespace(tile_id="bad",name="bad",auth_key=base64.b64encode(bytes(16)).decode()),
            SimpleNamespace(tile_id="0011223344556611",name="bad",auth_key="not a key"),
        ]
        with patch.object(app, "async_get_tiles", AsyncMock(return_value=records)):
            result = asyncio.run(app._login("synthetic@example.invalid", "synthetic-password"))
        self.assertEqual(len(result), 1)
        self.assertEqual(result[0]["title"], "Demo")

    def test_rejected_credentials_and_redirect_are_generic(self):
        with patch.object(app, "async_get_tiles", AsyncMock(side_effect=TileCloudAuthenticationError("sensitive upstream body"))):
            self.assertEqual(app.discover_owner_tiles("synthetic@example.invalid","not-real"), '{"status":"invalid_auth"}')
        with self.assertRaises(TileCloudError):
            asyncio.run(app._deny_redirect(None,None,None))

    def test_origin_is_fixed(self):
        asyncio.run(app._origin_check(None,None,SimpleNamespace(url=URL("https://production.tile-api.com/api/v1/clients"))))
        for url in ["https://elsewhere.invalid","http://production.tile-api.com","https://production.tile-api.com:8443","https://user@production.tile-api.com"]:
            with self.assertRaises(TileCloudError):
                asyncio.run(app._origin_check(None,None,SimpleNamespace(url=URL(url))))
