"""Offline owner-side sharing tests. Never connect to Tile or log real data."""
import base64
import json
from pathlib import Path
from types import SimpleNamespace
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
import owner_sharing as sharing
from tile_legacy_compat.exceptions import TileCloudError

SUBJECT = "00000000-0000-4000-8000-000000000001"
OTHER = "00000000-0000-4000-8000-000000000002"
THIRD = "00000000-0000-4000-8000-000000000003"
TILE = "0011223344556677"
OTHER_TILE = "0011223344556688"
KEY = base64.b64encode(bytes(range(16))).decode()
EMAIL = "Owner@Example.invalid"
RECIPIENT = "friend@example.invalid"
NORMALISED = "friend@example.invalid"


def detail(ident=TILE, owner=SUBJECT, relations=None, users=None, **extra):
    body = {
        "tile_uuid": ident,
        "owner_user_uuid": owner,
        "tile_type": "TILE",
        "name": "Example tracker",
        "auth_key": KEY,
    }
    if relations is not None:
        body["all_user_node_relationships"] = relations
    if users is not None:
        body["users"] = users
    body.update(extra)
    return body


def relation(rid, user_id, other_id, mode, node_id=TILE):
    return {
        "id": rid,
        "node_id": node_id,
        "user_id": user_id,
        "other_user_id": other_id,
        "mode": mode,
        "last_modified_timestamp": 1,
    }


class FakeResponse:
    def __init__(self, status, result=None, *, result_code=0, raw=None):
        self.status = status
        if raw is not None:
            payload = raw
        else:
            payload = json.dumps({"result_code": result_code, "result": result}).encode()
        self._payload = payload

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_):
        return None

    @property
    def content(self):
        payload = self._payload

        async def chunks(_size):
            if payload:
                yield payload

        return SimpleNamespace(iter_chunked=chunks)


class FakeSession:
    """Scripted fake transport recording request shapes."""

    def __init__(self, handler):
        self.handler = handler
        self.calls = []
        self.headers_seen = []

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_):
        return None

    def request(self, method, url, **kwargs):
        endpoint = url.removeprefix(sharing.API_URL + "/")
        self.calls.append(
            (
                method,
                endpoint,
                dict(kwargs.get("data") or {}),
                kwargs.get("headers") or {},
                kwargs.get("allow_redirects"),
            )
        )
        self.headers_seen.append(kwargs.get("headers") or {})
        return self.handler(method, endpoint, kwargs)


def login_handler(detail_obj, *, tile_states=None, status_override=None,
                  mutation_status=200, mutation_result=None):
    states = [{"tile_id": TILE}] if tile_states is None else tile_states

    def handler(method, endpoint, kwargs):
        if status_override is not None and endpoint == "tiles/tile_states":
            return FakeResponse(status_override)
        if method == "put" and endpoint.startswith("clients/"):
            return FakeResponse(200, {})
        if method == "post" and endpoint.endswith("/sessions"):
            return FakeResponse(200, {"user": {"user_uuid": SUBJECT}})
        if method == "get" and endpoint == "tiles/tile_states":
            return FakeResponse(200, states)
        if method == "get" and endpoint == f"tiles/{TILE}":
            if callable(detail_obj):
                return detail_obj()
            return FakeResponse(200, detail_obj)
        if (
            (method == "put" and endpoint == f"users/{SUBJECT}/user_tiles/{TILE}")
            or (method == "delete" and endpoint == f"users/{SUBJECT}/user_tiles/{TILE}")
            or (method == "post" and endpoint == "users/user_tiles/accept_tile_share")
        ):
            if mutation_status != 200:
                return FakeResponse(mutation_status)
            if mutation_result is not None:
                return FakeResponse(204)
            return FakeResponse(200, {})
        raise AssertionError(f"Unexpected request {method} {endpoint}")

    return handler


def run_with(session, fn):
    with patch.object(sharing.aiohttp, "ClientSession", return_value=session), \
            patch.object(sharing.aiohttp, "TCPConnector"):
        return json.loads(fn())


class SharingValidationTests(unittest.TestCase):
    def test_email_validation_is_conservative_and_domain_lowercased(self):
        self.assertEqual(sharing.normalise_email("  Friend@Example.COM "), "Friend@example.com")
        self.assertTrue(sharing.same_email("Friend@Example.COM", "friend@example.com"))
        for invalid in (
            None, "", "x", "a@", "@example.com", "friend@example",
            "friend@example.c", "friend@example.123", "a b@example.com",
            "a\nb@example.com", "a..b@example.com", ".a@example.com",
            "a.@example.com", "a@-example.com", "a@example-.com",
            "a@" + ("x" * 64) + ".com", "a" * 65 + "@example.com",
            "a@example.com\n", "a@b@example.com",
        ):
            self.assertIsNone(sharing.normalise_email(invalid), repr(invalid))

    def test_token_validation_rejects_empty_whitespace_control_and_oversize(self):
        self.assertEqual(sharing.normalise_token("  abcDEF0123._-  "), "abcDEF0123._-")
        for invalid in (None, "", "   ", "a b", "a\nb", "x" * (sharing.MAX_TOKEN_LENGTH + 1), 12):
            self.assertIsNone(sharing.normalise_token(invalid))

    def test_relationship_parser_keeps_only_current_subjects_outgoing_and_incoming(self):
        relations = {
            "r1": relation("r1", SUBJECT, OTHER, "GRANTER"),
            "r2": relation("r2", SUBJECT, THIRD, "INVITER"),
            "r3": relation("r3", SUBJECT, OTHER, "GRANTEE"),
            "r4": relation("r4", SUBJECT, THIRD, "OWNER"),
            "r5": relation("r5", OTHER, SUBJECT, "GRANTER"),  # wrong subject
            "r6": relation("r6", SUBJECT, THIRD, "GRANTER", node_id=OTHER_TILE),
        }
        users = {
            OTHER: {"id": OTHER, "email": RECIPIENT, "full_name": "Private Name"},
            THIRD: {"id": THIRD, "email": "Pending@Example.invalid"},
        }
        rows = sharing.parse_relationships(detail(relations=relations, users=users), SUBJECT, TILE)
        self.assertEqual(
            [(r["direction"], r["mode"], r["pending"], r.get("email")) for r in rows],
            [
                ("outgoing", "GRANTER", False, RECIPIENT),
                ("outgoing", "INVITER", True, "Pending@example.invalid"),
                ("incoming", "GRANTEE", False, RECIPIENT),
            ],
        )
        encoded = json.dumps(rows)
        for forbidden in (SUBJECT, OTHER, THIRD, "Private Name", KEY, "r1"):
            self.assertNotIn(forbidden, encoded)

    def test_relationship_parser_handles_missing_emails_and_fails_closed_on_bad_shapes(self):
        rows = sharing.parse_relationships(
            detail(relations=[relation("r1", SUBJECT, OTHER, "GRANTER")]), SUBJECT, TILE
        )
        self.assertEqual(rows, [{"direction": "outgoing", "mode": "GRANTER", "pending": False}])
        self.assertEqual(sharing.parse_relationships(detail(), SUBJECT, TILE), [])
        for bad in (
            detail(relations={"x": "not-a-dict"}),
            detail(relations="not-a-map"),
            detail(relations=[relation("r1", SUBJECT, OTHER, "GRANTER")] * (sharing.MAX_RELATIONSHIPS + 1)),
        ):
            with self.assertRaises(TileCloudError):
                sharing.parse_relationships(bad, SUBJECT, TILE)
        with self.assertRaises(TileCloudError):
            sharing.parse_relationships(detail(), "not-a-uuid", TILE)

    def test_owner_target_requires_exact_membership_owner_and_noncontradictory_flag(self):
        self.assertTrue(sharing.owner_detail_valid(TILE, {TILE}, SUBJECT, detail()))
        self.assertTrue(sharing.owner_detail_valid(TILE, {TILE}, SUBJECT, detail(owned=True)))
        for args in (
            (TILE, set(), SUBJECT, detail()),
            (TILE, {TILE}, SUBJECT, detail(owner=OTHER)),
            (TILE, {TILE}, SUBJECT, detail(owned=False)),
            (TILE, {TILE}, SUBJECT, detail(tile_type="PHONE")),
            (TILE, {TILE}, SUBJECT, detail(name=" ")),
            (OTHER_TILE, {TILE}, SUBJECT, detail()),
            (TILE, {TILE}, None, detail()),
        ):
            self.assertFalse(sharing.owner_detail_valid(*args))


class SharingNetworkTests(unittest.TestCase):
    def test_list_uses_only_ordinary_read_routes_and_returns_minimal_relationships(self):
        relations = {
            "r1": relation("r1", SUBJECT, OTHER, "GRANTER"),
            "r2": relation("r2", SUBJECT, THIRD, "INVITER"),
        }
        users = {
            OTHER: {"id": OTHER, "email": RECIPIENT},
            THIRD: {"id": THIRD, "email": "pending@example.invalid"},
        }
        session = FakeSession(login_handler(detail(relations=relations, users=users)))
        result = run_with(
            session,
            lambda: sharing.list_sharing_relationships(EMAIL, "not-a-real-password", TILE),
        )
        self.assertEqual(result["status"], "ok")
        self.assertEqual(len(result["sharing"]), 2)
        self.assertEqual([c[:2] for c in session.calls], [
            ("put", session.calls[0][1]),
            ("post", session.calls[1][1]),
            ("get", "tiles/tile_states"),
            ("get", f"tiles/{TILE}"),
        ])
        self.assertNotIn("users/", " ".join(c[1] for c in session.calls))
        for header in session.headers_seen:
            self.assertNotIn("tile_request_signature", header)
            self.assertNotIn("tile_request_timestamp", header)
            self.assertTrue(header["tile_client_uuid"])
        self.assertTrue(all(c[4] is False for c in session.calls))
        encoded = json.dumps(result)
        self.assertIn(RECIPIENT, encoded)
        for forbidden in (SUBJECT, OTHER, THIRD, KEY, "r1", "r2", "not-a-real-password"):
            self.assertNotIn(forbidden, encoded)

    def test_list_rejects_non_owner_and_reports_provider_auth_denials_cleanly(self):
        shared = FakeSession(login_handler(detail(owner=OTHER)))
        self.assertEqual(
            run_with(shared, lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE))["status"],
            "not_owner",
        )
        for status, expected in ((401, "invalid_auth"), (403, "forbidden"), (419, "invalid_auth")):
            denied = FakeSession(login_handler(detail(), status_override=status))
            self.assertEqual(
                run_with(denied, lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE))["status"],
                expected,
            )
        detail_denied = FakeSession(login_handler(lambda: FakeResponse(412)))
        self.assertEqual(
            run_with(detail_denied, lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE))["status"],
            "target_unavailable",
        )
        missing = FakeSession(login_handler(detail(), tile_states=[{"tile_id": OTHER_TILE}]))
        self.assertEqual(
            run_with(missing, lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE))["status"],
            "invalid_target",
        )

    def test_list_handles_nonzero_result_code_redirect_and_invalid_input_without_details(self):
        rejected = FakeSession(login_handler(detail()))
        # Non-zero result code from the detail read.
        def handler(method, endpoint, kwargs):
            if endpoint == f"tiles/{TILE}":
                return FakeResponse(200, result_code=42)
            return login_handler(detail())(method, endpoint, kwargs)

        rejected = FakeSession(handler)
        self.assertEqual(
            run_with(rejected, lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE))["status"],
            "rejected",
        )
        redirect = FakeSession(lambda *_: FakeResponse(302))
        self.assertEqual(
            run_with(redirect, lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE))["status"],
            "unavailable",
        )
        self.assertEqual(
            sharing.list_sharing_relationships("", "pw", TILE), '{"status":"invalid_target"}'
        )
        self.assertEqual(
            sharing.list_sharing_relationships(EMAIL, "pw", "../bad"),
            '{"status":"invalid_target"}',
        )

    def test_mutations_enabled_experimentally_but_accept_stays_disabled_without_network(self):
        self.assertTrue(sharing.MUTATIONS_ENABLED)
        self.assertFalse(sharing.ACCEPT_SHARE_ENABLED)
        calls = []

        def fail_session(**_kwargs):
            calls.append(True)
            raise AssertionError("No network session may be opened for disabled acceptance")

        with patch.object(sharing.aiohttp, "ClientSession", side_effect=fail_session):
            self.assertEqual(
                sharing.accept_tile_share(EMAIL, "pw", "opaque-token-123"),
                '{"status":"accept_disabled"}',
            )
        self.assertEqual(calls, [])

    def test_disabled_override_blocks_invite_and_unshare_before_network(self):
        calls = []

        def fail_session(**_kwargs):
            calls.append(True)
            raise AssertionError("No network session may be opened while disabled")

        with patch.object(sharing, "MUTATIONS_ENABLED", False), \
                patch.object(sharing.aiohttp, "ClientSession", side_effect=fail_session):
            self.assertEqual(
                sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT),
                '{"status":"disabled"}',
            )
            self.assertEqual(
                sharing.unshare_tile_share(EMAIL, "pw", TILE, RECIPIENT),
                '{"status":"disabled"}',
            )
            self.assertEqual(
                sharing.accept_tile_share(EMAIL, "pw", "opaque-token-123"),
                '{"status":"accept_disabled"}',
            )
        self.assertEqual(calls, [])

    def test_invite_and_unshare_validation_and_gates_happen_before_network_or_mutation(self):
        self.assertEqual(
            sharing.invite_tile_share(EMAIL, "pw", TILE, "bad email"),
            '{"status":"invalid_email"}',
        )
        self.assertEqual(
            sharing.invite_tile_share(EMAIL, "pw", TILE, EMAIL),
            '{"status":"self_share"}',
        )
        self.assertEqual(
            sharing.accept_tile_share(EMAIL, "pw", " "),
            '{"status":"invalid_token"}',
        )
        # Already shared: detail preflight returns before PUT.
        session = FakeSession(login_handler(detail(
            relations=[relation("r1", SUBJECT, OTHER, "GRANTER")],
            users={OTHER: {"id": OTHER, "email": RECIPIENT}},
        )))
        self.assertEqual(
            run_with(session, lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT))["status"],
            "already_shared",
        )
        self.assertFalse(any(c[0] == "put" and c[1].startswith("users/") for c in session.calls))
        # Not shared: no DELETE.
        empty = FakeSession(login_handler(detail()))
        self.assertEqual(
            run_with(empty, lambda: sharing.unshare_tile_share(EMAIL, "pw", TILE, RECIPIENT))["status"],
            "not_shared",
        )
        self.assertFalse(any(c[0] == "delete" for c in empty.calls))
        # Non-owner target: neither invite nor unshare calls a share route.
        shared = FakeSession(login_handler(detail(owner=OTHER)))
        self.assertEqual(
            run_with(shared, lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT))["status"],
            "not_owner",
        )
        self.assertFalse(any(c[1].startswith("users/") for c in shared.calls))

    def test_invite_request_shape_matches_apk_and_has_no_signed_headers(self):
        session = FakeSession(login_handler(detail()))
        result = run_with(
            session,
            lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, " Friend@Example.INVALID "),
        )
        self.assertEqual(result, {"status": "ok"})
        mutation = [c for c in session.calls if c[1].startswith("users/")]
        self.assertEqual(len(mutation), 1)
        method, endpoint, data, headers, redirect = mutation[0]
        self.assertEqual(method, "put")
        self.assertEqual(endpoint, f"users/{SUBJECT}/user_tiles/{TILE}")
        self.assertEqual(data, {"mode": "INVITER", "otherUserEmail": "Friend@example.invalid"})
        self.assertNotIn("tile_request_signature", headers)
        self.assertNotIn("tile_request_timestamp", headers)
        self.assertIs(redirect, False)
        encoded = json.dumps(result)
        self.assertNotIn(RECIPIENT, encoded)
        self.assertNotIn("example", encoded.lower())

    def test_unshare_request_shape_uses_delete_form_body(self):
        session = FakeSession(login_handler(detail(
            relations=[relation("r1", SUBJECT, OTHER, "GRANTER")],
            users={OTHER: {"id": OTHER, "email": RECIPIENT}},
        )))
        result = run_with(
            session,
            lambda: sharing.unshare_tile_share(EMAIL, "pw", TILE, "FRIEND@example.invalid"),
        )
        self.assertEqual(result, {"status": "ok"})
        mutation = [c for c in session.calls if c[1].startswith("users/")]
        self.assertEqual(len(mutation), 1)
        method, endpoint, data, headers, redirect = mutation[0]
        self.assertEqual(method, "delete")
        self.assertEqual(endpoint, f"users/{SUBJECT}/user_tiles/{TILE}")
        self.assertEqual(data, {"otherUserEmail": "FRIEND@example.invalid"})
        self.assertNotIn("tile_request_signature", headers)
        self.assertIs(redirect, False)

    def test_accept_stays_disabled_with_valid_token_and_never_echoes_it(self):
        token = "synthetic-opaque-token-123"
        session = FakeSession(login_handler(detail()))
        result = run_with(
            session,
            lambda: sharing.accept_tile_share(EMAIL, "pw", "  " + token + "  "),
        )
        self.assertEqual(result, {"status": "accept_disabled"})
        self.assertEqual(session.calls, [])
        self.assertNotIn(token, json.dumps(result))

    def test_provider_rejections_map_cleanly_without_leaking_body(self):
        for status, expected in (
            (400, "rejected"), (403, "forbidden"), (409, "rejected"),
            (401, "invalid_auth"), (419, "invalid_auth"), (429, "unavailable"),
            (500, "unavailable"), (503, "unavailable"),
        ):
            session = FakeSession(login_handler(detail(), mutation_status=status))
            result = run_with(
                session,
                lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT),
            )
            self.assertEqual(result["status"], expected, status)
            self.assertEqual(set(result), {"status"})
            self.assertEqual(
                len([c for c in session.calls if c[1].startswith("users/")]), 1, status
            )
        # 404 on invite is the official pending-invite path, still a single attempt.
        session = FakeSession(login_handler(detail(), mutation_status=404))
        self.assertEqual(
            run_with(session, lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT)),
            {"status": "invited"},
        )
        self.assertEqual(len([c for c in session.calls if c[1].startswith("users/")]), 1)
        # Non-zero result code on a 200 share response is rejected.
        with_relation = detail(
            relations=[relation("r1", SUBJECT, OTHER, "GRANTER")],
            users={OTHER: {"id": OTHER, "email": RECIPIENT}},
        )
        session = FakeSession(login_handler(with_relation))
        def bad_result(method, endpoint, kwargs):
            if endpoint.startswith("users/"):
                return FakeResponse(200, result_code=7)
            return login_handler(with_relation)(method, endpoint, kwargs)
        session.handler = bad_result
        self.assertEqual(
            run_with(
                session,
                lambda: sharing.unshare_tile_share(
                    EMAIL, "pw", TILE, RECIPIENT,
                ),
            )["status"],
            "rejected",
        )
        self.assertEqual(len([c for c in session.calls if c[1].startswith("users/")]), 1)

    def test_mutations_are_single_attempt_with_no_auto_retry(self):
        for status, expected in (
            (401, "invalid_auth"), (403, "forbidden"), (409, "rejected"),
            (429, "unavailable"), (500, "unavailable"), (503, "unavailable"),
        ):
            session = FakeSession(login_handler(detail(), mutation_status=status))
            result = run_with(
                session,
                lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT),
            )
            self.assertEqual(result, {"status": expected}, status)
            mutations = [c for c in session.calls if c[1].startswith("users/")]
            self.assertEqual(len(mutations), 1, status)
            self.assertEqual(len(session.calls), 5, status)

        def raise_on_mutation(method, endpoint, kwargs):
            if endpoint.startswith("users/"):
                raise OSError("synthetic transport failure")
            return login_handler(detail())(method, endpoint, kwargs)

        session = FakeSession(raise_on_mutation)
        result = run_with(
            session,
            lambda: sharing.invite_tile_share(EMAIL, "pw", TILE, RECIPIENT),
        )
        self.assertEqual(result, {"status": "unavailable"})
        self.assertEqual(len([c for c in session.calls if c[1].startswith("users/")]), 1)
        self.assertEqual(len(session.calls), 5)

        # A failed read-only list is likewise a single session/attempt.
        session = FakeSession(login_handler(detail(), status_override=401))
        result = run_with(
            session,
            lambda: sharing.list_sharing_relationships(EMAIL, "pw", TILE),
        )
        self.assertEqual(result, {"status": "invalid_auth"})
        self.assertEqual(len(session.calls), 3)


if __name__ == "__main__":
    unittest.main()
