"""Synthetic-only tests; no network or credentials."""
import asyncio
from email.utils import formatdate
from http.cookies import SimpleCookie
import json
from types import SimpleNamespace
import pathlib
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / "main" / "python"))
import network_map as m
import owner_account as owner
from tracker_device_info import extract_device_info


class NetworkMapTests(unittest.TestCase):
    def setUp(self):
        self.now = 1_800_000_000_000
        self.id = "0123456789abcdef"
        self.members = m.enrolled_members([self.id], [{"tile_id":self.id}])
        self.obj = {"tile_uuid": self.id, "last_tile_state": {
            "tile_uuid": self.id, "owned": True, "latitude": 1.2, "longitude": 2.3,
            "h_accuracy": 5.0, "timestamp": self.now - 1000, "client_uuid": "discard"
        }, "auth_key": "discard"}

    def test_wrong_owner_or_id(self):
        self.assertIsNone(m.parse_report(self.id, dict(self.obj, tile_uuid="0000000000000000"), self.now, self.members))
        self.assertIsNone(m.parse_report(self.id, dict(self.obj, owned=False), self.now, self.members))
        self.obj["last_tile_state"]["owned"] = False
        # Actual published fixture and authorised vendor detail shape: the
        # observation flag is false even with authenticated membership.
        self.assertIsNotNone(m.parse_report(self.id, self.obj, self.now, self.members))
        self.assertIsNone(m.parse_report(self.id, self.obj, self.now, frozenset()))
        self.obj["last_tile_state"]["tile_uuid"] = "0000000000000000"
        self.assertIsNone(m.parse_report(self.id, self.obj, self.now, self.members))

    def test_only_safe_fields(self):
        value = m.parse_report(self.id, self.obj, self.now, self.members)
        self.assertEqual(set(value), {"id", "latitude", "longitude", "accuracyMetres", "reportedAt", "fetchedAt"})
        self.assertNotIn("discard", json.dumps(value))

    def test_battery_independent_of_missing_location_and_no_percent(self):
        self.obj["battery_status"] = "LEVEL2"
        self.obj["last_tile_state"] = None
        self.assertIsNone(m.parse_report(self.id, self.obj, self.now, self.members))
        self.assertEqual(m.parse_battery(self.id, self.obj, self.now, self.members),
                         {"id": self.id, "reportedStatus": "LEVEL2", "fetchedAt": self.now})
        for unsupported in (None, "UNKNOWN", 50, "50"):
            self.obj["battery_status"] = unsupported
            self.assertIsNone(m.parse_battery(self.id, self.obj, self.now, self.members))
        self.obj["battery_status"] = "NONE"
        self.assertIsNone(m.parse_battery(self.id, dict(self.obj, owned="false"), self.now, self.members))
        self.assertIsNone(m.parse_battery(self.id, dict(self.obj, tile_uuid="0000000000000000"), self.now, self.members))

    def test_bad_values_and_stale_report(self):
        state = self.obj["last_tile_state"]
        state["timestamp"] = self.now - 90_000
        self.assertEqual(m.parse_report(self.id, self.obj, self.now, self.members)["reportedAt"], self.now - 90_000)
        state["latitude"] = 91
        self.assertIsNone(m.parse_report(self.id, self.obj, self.now, self.members))
        state["latitude"] = float("nan")
        self.assertIsNone(m.parse_report(self.id, self.obj, self.now, self.members))
        state["latitude"] = 0.0
        state["h_accuracy"] = -1
        self.assertIsNone(m.parse_report(self.id, self.obj, self.now, self.members)["accuracyMetres"])

    def test_authenticated_membership_is_rechecked_before_each_detail_fetch(self):
        missing="0000000000000001"
        unrelated="0000000000000002"
        calls=[]
        self.obj["last_tile_state"]["owned"]=False
        self.obj["last_tile_state"]["timestamp"]=m._now()-1000

        class Response:
            status=200
            def __init__(self,result):
                payload=json.dumps({"result_code":0,"result":result}).encode()
                async def chunks(_size):
                    yield payload
                self.content=SimpleNamespace(iter_chunked=chunks)
            async def __aenter__(self):return self
            async def __aexit__(self,*_):pass
            def raise_for_status(self):pass

        class Session:
            cookie_jar=SimpleNamespace(update_cookies=lambda *_args, **_kwargs:None)
            async def __aenter__(self):return self
            async def __aexit__(self,*_):pass
            def request(inner,method,url,**kwargs):
                endpoint=url.removeprefix(m.API_URL+"/")
                calls.append((method,endpoint))
                if method=="put":return Response({})
                if endpoint.endswith("/sessions"):return Response({})
                if endpoint=="tiles/tile_states":
                    return Response([{"tile_id":unrelated},{"tile_id":self.id.upper()},
                                     {"tile_id":"malformed"}, {"unknown":"ignored"}])
                if endpoint=="tiles/"+self.id:return Response(self.obj)
                raise AssertionError("Unexpected detail request")

        with patch.object(m.aiohttp,"ClientSession",return_value=Session()),patch.object(m.aiohttp,"TCPConnector"):
            fresh=asyncio.run(m._fetch([self.id,missing],None,"synthetic@example.invalid","synthetic",False))
            self.assertEqual(fresh["status"],"ok")
            self.assertEqual([r["id"] for r in fresh["reports"]],[self.id])
            self.assertEqual(fresh["unavailableCount"],1)
            self.assertIn(("get","tiles/tile_states"),calls)
            self.assertEqual([endpoint for method,endpoint in calls if method=="get" and endpoint!="tiles/tile_states"],["tiles/"+self.id])
            calls.clear()
            prior={"clientUuid":"00000000-0000-4000-8000-000000000001",
                   "expiresAt":m._now()+10000,"cookie":"session=synthetic"}
            resumed=asyncio.run(m._fetch([self.id,missing],prior,"","",False))
            self.assertEqual(resumed["status"],"ok")
            self.assertEqual(calls,[("get","tiles/tile_states"),("get","tiles/"+self.id)])

    def _session_fixture(self, provider_expiry, *, max_age=None, cookie_expiry=None, reject=None, revoke_cookie=False, subject=None):
        """Fake service responses with the actual aiohttp HTTPS cookie jar.
        No network connection or actual account data.
        """
        calls = []
        self.obj["last_tile_state"]["timestamp"] = self.now - 1_000
        id_ = self.id
        obj = self.obj

        class Response:
            def __init__(self, result, status=200):
                self.status = status
                payload = json.dumps({"result_code": 0, "result": result}).encode()
                async def chunks(_size):
                    yield payload
                self.content = SimpleNamespace(iter_chunked=chunks)
            async def __aenter__(self): return self
            async def __aexit__(self, *_): pass
            def raise_for_status(self):
                if self.status >= 400:
                    raise AssertionError("A rejected session must not read the response")

        class Session:
            def __init__(self):
                self.cookie_jar = m.aiohttp.CookieJar()
            async def __aenter__(self): return self
            async def __aexit__(self, *_): pass
            def request(inner, method, url, **kwargs):
                endpoint = url.removeprefix(m.API_URL + "/")
                calls.append((method, endpoint))
                if method == "put": return Response({})
                if endpoint.endswith("/sessions"):
                    cookie = SimpleCookie()
                    cookie["session"] = "fictional"
                    cookie["session"]["secure"] = True
                    cookie["session"]["path"] = "/api/v1"
                    if max_age is not None: cookie["session"]["max-age"] = str(max_age)
                    if cookie_expiry is not None: cookie["session"]["expires"] = formatdate(cookie_expiry / 1_000, usegmt=True)
                    inner.cookie_jar.update_cookies(cookie, response_url=m.URL(url))
                    return Response({"session_expiration_timestamp": provider_expiry, **({"user":{"user_uuid":subject}} if subject else {})})
                if reject == endpoint: return Response({}, status=401)
                assert inner.cookie_jar.filter_cookies(m.URL(url))["session"].value == "fictional"
                if endpoint == "tiles/tile_states": return Response([{"tile_id": id_}])
                if endpoint == "tiles/" + id_:
                    if revoke_cookie:
                        inner.cookie_jar.clear()
                        return Response({})  # server invalidated cookie; no authorised detail
                    return Response(obj)
                raise AssertionError("Unexpected session request")

        return calls, Session

    def test_remembered_server_session_survives_restart_beyond_a_day(self):
        provider_expiry = self.now + 30 * 24 * 60 * 60 * 1000
        calls, fixture = self._session_fixture(provider_expiry)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"):
            with patch.object(m, "_now", return_value=self.now):
                fresh = asyncio.run(m._fetch([self.id], None, "synthetic@example.invalid", "fictional", True))
                self.assertEqual(fresh["session"]["expiresAt"], provider_expiry)
                self.assertEqual(set(fresh["session"]), {"clientUuid", "expiresAt", "cookie"})
            restarted = json.loads(json.dumps(fresh["session"]))
            calls.clear()
            with patch.object(m, "_now", return_value=self.now + 14 * 24 * 60 * 60 * 1000):
                resumed = asyncio.run(m._fetch([self.id], restarted, "", "", True))
            self.assertEqual(resumed["status"], "ok")
            self.assertEqual(resumed["session"]["expiresAt"], provider_expiry)
            self.assertEqual(calls, [("get", "tiles/tile_states"), ("get", "tiles/" + self.id)])

    def test_metadata_is_retrieved_only_with_proven_owner_and_no_extra_reads(self):
        subject="00000000-0000-4000-8000-000000000001"
        other="00000000-0000-4000-8000-000000000002"
        self.obj.update({"owner_user_uuid":subject,"product":"TILE_PRO","visible":True})
        provider_expiry=self.now+86_400_000
        calls, fixture=self._session_fixture(provider_expiry,subject=subject)
        with patch.object(m.aiohttp,"ClientSession",side_effect=lambda **_:fixture()), patch.object(m.aiohttp,"TCPConnector"), patch.object(m,"_now",return_value=self.now):
            fresh=asyncio.run(m._fetch([self.id],None,"synthetic@example.invalid","fictional",True))
            self.assertEqual(fresh["deviceInfos"][0]["deviceInfo"]["model"],"Tile Pro")
            self.assertNotIn(subject,json.dumps(fresh))
            session=json.loads(json.dumps(fresh["session"]))
            self.assertIn("ownerSubjectDigest",session)
            calls.clear()
            resumed=asyncio.run(m._fetch([self.id],session,"","",True))
            self.assertEqual(resumed["deviceInfos"],fresh["deviceInfos"])
            self.assertEqual(calls,[("get","tiles/tile_states"),("get","tiles/"+self.id)])
            calls.clear()
            self.obj["owner_user_uuid"]=other
            changed=asyncio.run(m._fetch([self.id],session,"","",True))
            self.assertEqual(changed["deviceInfos"],[])
            self.assertTrue(changed["reports"])  # existing Map compatibility unchanged
            self.assertEqual(calls,[("get","tiles/tile_states"),("get","tiles/"+self.id)])

    def test_earlier_cookie_expires_is_preserved(self):
        provider_expiry = self.now + 30 * 24 * 60 * 60 * 1000
        cookie_expiry = self.now + 7 * 24 * 60 * 60 * 1000
        _, fixture = self._session_fixture(provider_expiry, cookie_expiry=cookie_expiry)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            fresh = asyncio.run(m._fetch([self.id], None, "synthetic@example.invalid", "fictional", True))
        self.assertEqual(fresh["session"]["expiresAt"], cookie_expiry)
        self.assertIsNone(m.parse_session(fresh["session"], cookie_expiry))

    def test_max_age_takes_precedence_and_is_never_extended(self):
        provider_expiry = self.now + 30 * 24 * 60 * 60 * 1000
        max_age = 4 * 24 * 60 * 60
        earlier_cookie_expiry = self.now + 2 * 24 * 60 * 60 * 1000
        _, fixture = self._session_fixture(provider_expiry, max_age=max_age, cookie_expiry=earlier_cookie_expiry)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            fresh = asyncio.run(m._fetch([self.id], None, "synthetic@example.invalid", "fictional", True))
        self.assertEqual(fresh["session"]["expiresAt"], self.now + max_age * 1000)

    def test_provider_expiry_is_not_extended_by_longer_cookie(self):
        provider_expiry = self.now + 4 * 24 * 60 * 60 * 1000
        _, fixture = self._session_fixture(provider_expiry, max_age=30 * 24 * 60 * 60)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            fresh = asyncio.run(m._fetch([self.id], None, "synthetic@example.invalid", "fictional", True))
        self.assertEqual(fresh["session"]["expiresAt"], provider_expiry)

    def test_unissued_provider_expiry_does_not_invent_session(self):
        _, fixture = self._session_fixture(None, max_age=30 * 24 * 60 * 60)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            fresh = asyncio.run(m._fetch([self.id], None, "synthetic@example.invalid", "fictional", True))
        self.assertEqual(fresh["status"], "ok")
        self.assertNotIn("session", fresh)

    def test_existing_short_expiry_is_not_extended_and_ends_without_network(self):
        prior = {"clientUuid": "00000000-0000-4000-8000-000000000001",
                 "expiresAt": self.now + 24 * 60 * 60 * 1000, "cookie": "session=fictional"}
        calls, fixture = self._session_fixture(self.now + 30 * 24 * 60 * 60 * 1000)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            resumed = asyncio.run(m._fetch([self.id], prior, "", "", True))
        self.assertEqual(resumed["session"]["expiresAt"], prior["expiresAt"])
        self.assertEqual(calls, [("get", "tiles/tile_states"), ("get", "tiles/" + self.id)])
        with patch.object(m.aiohttp, "ClientSession", side_effect=AssertionError("expired cookie must never open network")), patch.object(m, "_now", return_value=prior["expiresAt"]):
            expired = asyncio.run(m._fetch([self.id], prior, "", "", True))
        self.assertEqual(expired, {"status": "sign_in_required"})

    def test_revoked_server_cookie_requires_sign_in_without_fallback_login(self):
        prior = {"clientUuid": "00000000-0000-4000-8000-000000000001",
                 "expiresAt": self.now + 30 * 24 * 60 * 60 * 1000, "cookie": "session=fictional"}
        calls, fixture = self._session_fixture(prior["expiresAt"], reject="tiles/tile_states")
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            result = json.loads(m.refresh_network_map(json.dumps([self.id]), json.dumps(prior), "", "", True))
        self.assertEqual(result, {"status": "sign_in_required"})
        self.assertEqual(calls, [("get", "tiles/tile_states")])

    def test_explicit_cookie_loss_requires_durable_local_revocation_even_if_report_unavailable(self):
        prior = {"clientUuid": "00000000-0000-4000-8000-000000000001",
                 "expiresAt": self.now + 30 * 24 * 60 * 60 * 1000, "cookie": "session=fictional"}
        _, fixture = self._session_fixture(prior["expiresAt"], revoke_cookie=True)
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: fixture()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            result = asyncio.run(m._fetch([self.id], prior, "", "", True))
        self.assertEqual(result["status"], "unavailable")
        self.assertTrue(result.get("sessionInvalidated"))
        self.assertNotIn("session", result)

    def test_transport_unavailable_does_not_claim_session_revocation(self):
        prior = {"clientUuid": "00000000-0000-4000-8000-000000000001",
                 "expiresAt": self.now + 30 * 24 * 60 * 60 * 1000, "cookie": "session=fictional"}
        with patch.object(m.aiohttp, "ClientSession", side_effect=m.aiohttp.ClientConnectionError("synthetic offline")), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            result = json.loads(m.refresh_network_map(json.dumps([self.id]), json.dumps(prior), "", "", True))
        self.assertEqual(result, {"status": "unavailable"})

    def test_inventory_malformed_or_missing_member_is_not_authority(self):
        for states in (None,{},[{},{"tile_id":"0000000000000000"}]):
            members=m.enrolled_members([self.id],states)
            self.assertEqual(members,frozenset())
            self.assertIsNone(m.parse_report(self.id,self.obj,self.now,members))

    def test_expiry_and_origin_cookie_reject(self):
        session = {"clientUuid": "00000000-0000-4000-8000-000000000001", "cookie": "session=synthetic",
                   "expiresAt": self.now + 1000}
        self.assertIsNotNone(m.parse_session(session, self.now))
        self.assertIsNone(m.parse_session(session, self.now + 1000))
        self.assertIsNone(m.parse_session(dict(session, cookie="bad\r\nHeader:value"), self.now))
        for invalid in (False, str(self.now + 1000), self.now + 1000.5, 1 << 63):
            self.assertIsNone(m.parse_session(dict(session, expiresAt=invalid), self.now))
        self.assertIsNone(m.parse_session(dict(session, clientUuid=123), self.now))

    def test_no_credentials_or_session_does_not_connect(self):
        import asyncio
        with patch.object(m.aiohttp, "ClientSession", side_effect=AssertionError("network must not open")):
            self.assertEqual(asyncio.run(m._fetch([self.id], None, "", "", True)), {"status": "sign_in_required"})

    def test_unauthorised_discard_session(self):
        async def synthetic(*args):
            raise m.AuthExpired()
        with patch.object(m, "_fetch", synthetic):
            self.assertEqual(json.loads(m.refresh_network_map(json.dumps([self.id]), "", "", "", True)),
                             {"status": "sign_in_required"})

class LocationHistoryTests(unittest.TestCase):
    """Synthetic account history responses only; no real IDs or locations."""
    def setUp(self):
        self.now = 1_800_000_000_000
        self.start = self.now - 86_400_000
        self.id = "0123456789abcdef"
        self.other = "0000000000000002"
        self.session = {"clientUuid": "00000000-0000-4000-8000-000000000001",
                        "expiresAt": self.now + 2_000_000, "cookie": "session=fictional"}
        self.calls = []

    def point(self, at, lat=0.2, lon=0.4, tile=None):
        return {"tile_uuid": tile or self.id, "location_timestamp": at,
                "latitude": lat, "longitude": lon, "reporter": "discard"}

    def service(self, rows, *, status=200, code=0, states=None, delete_cookie=False, huge=False, complete="Y"):
        owner = self
        class Response:
            def __init__(self, result, result_code=0, status=200, huge=False):
                self.status = status
                payload = (b"x" * (m.MAX_RESPONSE_BYTES + 1) if huge else
                           json.dumps({"result_code": result_code, "result": result}).encode())
                async def chunks(size):
                    for i in range(0, len(payload), size):
                        yield payload[i:i+size]
                self.content = SimpleNamespace(iter_chunked=chunks)
            async def __aenter__(self): return self
            async def __aexit__(self, *_): pass
            def raise_for_status(self):
                if self.status >= 400:
                    raise AssertionError("Rejected history result must not be interpreted")
        class Session:
            def __init__(self):
                self.cookie_jar = m.aiohttp.CookieJar()
            async def __aenter__(self): return self
            async def __aexit__(self, *_): pass
            def request(self, method, url, **kwargs):
                endpoint = url.removeprefix(m.API_URL + "/")
                owner.calls.append((method, endpoint, kwargs.get("params")))
                if method == "put": return Response({})
                if endpoint.endswith("/sessions"):
                    cookie = SimpleCookie()
                    cookie["session"] = "fictional"
                    cookie["session"]["secure"] = True
                    cookie["session"]["path"] = "/api/v1"
                    self.cookie_jar.update_cookies(cookie, response_url=m.URL(url))
                    return Response({"session_expiration_timestamp": owner.session["expiresAt"]})
                assert self.cookie_jar.filter_cookies(m.URL(url))["session"].value == "fictional"
                if endpoint == "tiles/tile_states":
                    return Response(states if states is not None else [{"tile_id": owner.id}, {"tile_id": owner.other}])
                if endpoint == "tiles/location/history/" + owner.id:
                    if delete_cookie: self.cookie_jar.clear()
                    return Response({"complete_history": complete, "location_updates": rows}, code, status, huge)
                raise AssertionError("Unexpected request")
        return Session

    def fetch(self, rows, *, start=None, end=None, **kwargs):
        prior = kwargs.pop("prior", self.session)
        service = self.service(rows, **kwargs)
        start = self.start if start is None else start
        end = self.now if end is None else end
        with patch.object(m.aiohttp, "ClientSession", side_effect=lambda **_: service()), patch.object(m.aiohttp, "TCPConnector"), patch.object(m, "_now", return_value=self.now):
            return json.loads(m.refresh_location_history(self.id, json.dumps(prior) if prior is not None else "",
                              "synthetic@example.invalid" if prior is None else "",
                              "fictional" if prior is None else "", True, start, end))

    def test_explicit_owned_history_uses_only_inventory_and_one_read(self):
        result = self.fetch([self.point(self.now - 30_000), self.point(self.now - 60_000),
                             self.point(self.now - 30_000)])
        self.assertEqual(result["status"], "ok")
        self.assertEqual(result["rangeStart"], self.start)
        self.assertEqual(result["rangeEnd"], self.now)
        self.assertEqual(result["fetchedAt"], self.now)
        self.assertEqual(result["history"], [
            {"id": self.id, "latitude": .2, "longitude": .4, "reportedAt": self.now - 30_000},
            {"id": self.id, "latitude": .2, "longitude": .4, "reportedAt": self.now - 60_000}])
        self.assertFalse(result["truncated"])
        self.assertEqual(result["providerPoints"], 2)
        self.assertTrue(result["providerComplete"])
        self.assertEqual(result["session"], self.session)
        self.assertEqual(self.calls, [
            ("get", "tiles/tile_states", None),
            ("get", "tiles/location/history/" + self.id,
             {"aggregation": "False", "start_ts": self.start, "end_ts": self.now})])
        self.assertNotIn("discard", json.dumps(result))

    def test_history_accepts_24h_7d_and_30d_request_windows(self):
        for window in (86_400_000, 7 * 86_400_000, 30 * 86_400_000):
            self.calls.clear()
            start = self.now - window
            result = self.fetch([self.point(start + 1), self.point(self.now - 1)],
                                start=start, end=self.now)
            self.assertEqual(result["status"], "ok")
            self.assertEqual(result["rangeStart"], start)
            self.assertEqual(result["rangeEnd"], self.now)
            self.assertEqual([row["reportedAt"] for row in result["history"]],
                             [self.now - 1, start + 1])
            self.assertEqual(self.calls, [
                ("get", "tiles/tile_states", None),
                ("get", "tiles/location/history/" + self.id,
                 {"aggregation": "False", "start_ts": start, "end_ts": self.now})])

    def test_history_filters_outside_requested_wider_window(self):
        start = self.now - 30 * 86_400_000
        result = self.fetch([
            self.point(start - 1),
            self.point(start),
            self.point(self.now - 29 * 86_400_000),
            self.point(self.now),
            self.point(self.now + 1),
        ], start=start, end=self.now)
        self.assertEqual(result["status"], "ok")
        self.assertEqual([row["reportedAt"] for row in result["history"]],
                         [self.now, self.now - 29 * 86_400_000, start])
        self.assertEqual((result["providerPoints"], result["truncated"]), (3, False))
        self.assertEqual(len(self.calls), 2)

    def test_history_reports_provider_count_and_partial_completion_honestly(self):
        points = [self.point(self.now - n) for n in range(130, 0, -1)]
        truncated = self.fetch(points + points)
        self.assertTrue(truncated["truncated"])
        self.assertEqual(truncated["providerPoints"], 130)
        self.assertEqual(len(truncated["history"]), 128)
        self.assertTrue(truncated["providerComplete"])
        partial = self.fetch([self.point(self.now - 1)], complete="N")
        self.assertEqual(partial["status"], "ok")
        self.assertEqual(partial["history"][0]["reportedAt"], self.now - 1)
        self.assertFalse(partial["providerComplete"])
        unknown = self.fetch([self.point(self.now - 1)], complete="synthetic")
        self.assertIsNone(unknown["providerComplete"])
        empty_partial = self.fetch([], complete="N")
        self.assertEqual(empty_partial["status"], "ok")
        self.assertEqual(empty_partial["history"], [])
        self.assertEqual(empty_partial["providerPoints"], 0)
        self.assertFalse(empty_partial["providerComplete"])

    def test_unowned_selection_stops_after_authenticated_membership(self):
        result = self.fetch([self.point(self.now - 1)], states=[{"tile_id": self.other}])
        self.assertEqual(result, {"status": "unavailable", "sessionInvalidated": True})
        self.assertEqual(self.calls, [("get", "tiles/tile_states", None)])

    def test_mismatched_history_identity_rejects_whole_response(self):
        result = self.fetch([self.point(self.now - 3), self.point(self.now - 2, tile=self.other)])
        self.assertEqual(result["status"], "unavailable")
        self.assertNotIn("history", result)
        self.assertNotIn(self.other, json.dumps(result))
        self.assertEqual(len(self.calls), 2)

    def test_only_valid_millisecond_in_range_legal_coordinates(self):
        result = self.fetch([
            self.point(self.now - 2, tile=self.id.upper()),
            self.point(self.start - 1),
            self.point(self.now + 1),
            self.point(self.now // 1000),
            self.point(float(self.now - 10)),
            self.point(True),
            self.point(self.now - 3, lat=91),
            self.point(self.now - 4, lon=-181),
            self.point(self.now - 5, lat=True),
            self.point(self.now - 6, lat=float("nan")),
            self.point(self.now - 7, lon="0.4"),
        ])
        self.assertEqual(result["status"], "ok")
        self.assertEqual(result["history"], [{"id": self.id, "latitude": .2, "longitude": .4, "reportedAt": self.now - 2}])
        self.assertNotIn("accuracyMetres", result["history"][0])

    def test_history_valid_empty_result_is_distinct_from_invalid_points(self):
        empty = self.fetch([])
        self.assertEqual(empty["status"], "ok")
        self.assertEqual(empty["history"], [])
        bad = self.fetch([self.point(self.now // 1_000)])
        self.assertEqual(bad["status"], "unavailable")
        self.assertNotIn("history", bad)

    def test_history_bounded_newest_distinct_order(self):
        points = [self.point(self.now - n) for n in range(130, 0, -1)]
        result = self.fetch(points + points)
        self.assertTrue(result["truncated"])
        self.assertEqual(len(result["history"]), 128)
        self.assertEqual([row["reportedAt"] for row in result["history"]],
                         [self.now - n for n in range(1, 129)])

    def test_history_raw_row_limit_is_fail_closed(self):
        with self.assertRaises(m.TileCloudError):
            m.parse_history(self.id, {"complete_history": "synthetic",
                            "location_updates": [self.point(self.now - 1)] * (m.MAX_HISTORY_RAW_ROWS + 1)},
                            frozenset({self.id}), self.start, self.now)

    def test_response_byte_limit_is_fail_closed(self):
        result = self.fetch([], huge=True)
        self.assertEqual(result["status"], "unavailable")
        self.assertNotIn("history", result)
        self.assertEqual(len(self.calls), 2)

    def test_history_entitlement_rejection_does_not_retry_or_reauthenticate(self):
        for status, code in [(403, 0), (412, 0), (302, 0), (200, 1)]:
            self.calls.clear()
            result = self.fetch([], status=status, code=code)
            self.assertEqual(result["status"], "not_available" if status in (403, 412) else "unavailable")
            self.assertEqual(result["session"], self.session)
            self.assertEqual(len(self.calls), 2)  # no extra auth, fallback, retry or redirect

    def test_history_auth_rejection_and_explicit_cookie_loss(self):
        result = self.fetch([], status=401)
        self.assertEqual(result, {"status": "sign_in_required"})
        self.assertEqual(len(self.calls), 2)
        result = self.fetch([self.point(self.now - 1)], delete_cookie=True)
        self.assertEqual(result["status"], "ok")
        self.assertTrue(result["sessionInvalidated"])
        self.assertNotIn("session", result)

    def test_history_current_window_and_exact_id_validate_before_network(self):
        month = 30 * 86_400_000
        invalid = [
            (self.id, self.now - month - 1, self.now),
            (self.id, self.start, self.now + 60_001),
            (self.id, self.start - 120_000, self.now - 120_000),
            (self.id, self.now - month, self.now + 1),
            (self.id, True, self.now),
            (self.id, float(self.start), self.now),
            (self.id, self.start, self.start),
            ("../other", self.start, self.now),
        ]
        with patch.object(m.aiohttp, "ClientSession") as client, patch.object(m, "_now", return_value=self.now):
            for tid, start, end in invalid:
                result = json.loads(m.refresh_location_history(tid, json.dumps(self.session), "", "", True, start, end))
                self.assertEqual(result, {"status": "unavailable"})
            client.assert_not_called()

    def test_history_expired_session_does_not_connect_without_explicit_sign_in(self):
        expired = dict(self.session, expiresAt=self.now)
        with patch.object(m.aiohttp, "ClientSession") as client, patch.object(m, "_now", return_value=self.now):
            result = json.loads(m.refresh_location_history(self.id, json.dumps(expired), "", "", True, self.start, self.now))
            self.assertEqual(result, {"status": "sign_in_required"})
            client.assert_not_called()

    def test_history_fresh_owner_login_reuses_existing_normal_flow(self):
        result = self.fetch([self.point(self.now - 1)], prior=None)
        self.assertEqual(result["status"], "ok")
        self.assertEqual(result["session"]["expiresAt"], self.session["expiresAt"])
        self.assertEqual([method for method, _, _ in self.calls], ["put", "post", "get", "get"])
        self.assertEqual(self.calls[2], ("get", "tiles/tile_states", None))
        self.assertEqual(self.calls[3][1], "tiles/location/history/" + self.id)
        self.assertNotIn("synthetic@example.invalid", json.dumps(result))

NOW = 1_800_000_000_000
ID = "0011223344556677"
SUBJECT = "00000000-0000-4000-8000-000000000001"
OTHER = "00000000-0000-4000-8000-000000000002"
CLIENT = "00000000-0000-4000-8000-000000000003"
DETAIL = dict(tile_uuid=ID, tile_type="TILE", owner_user_uuid=SUBJECT,
              name="Synthetic tracker", product="TILE_PRO", archetype="KEYS",
              hw_version="01.02", firmware_version="12.3.4",
              visible=False, is_dead=True, metadata={"battery_replaced_at": "1700000000000"},
              last_tile_state={"tile_uuid": ID, "is_lost": True, "lost_timestamp": NOW - 1},
              auth_key="discard", serial_number="discard", latitude=1.2)


class DeviceInfoTests(unittest.TestCase):
    def test_exact_safe_fields_and_optional_date(self):
        info = extract_device_info(DETAIL,NOW,ID)
        self.assertEqual(info, dict(fetchedAt=NOW,model="Tile Pro",family="Keys",hardware="01.02",
                                   firmware="12.3.4",batteryReplacedAt=1_700_000_000_000,
                                   lost=True,lostAt=NOW-1,hidden=True,inactive=True))
        self.assertNotIn("discard", json.dumps(info))
        self.assertNotIn(SUBJECT,json.dumps(info))

    def test_unknown_or_malformed_values_do_not_infer_model_or_state(self):
        self.assertIsNone(extract_device_info(dict(product="DUTCH1", archetype=ID,
            hw_version=ID, firmware_version=5, visible=1, is_dead="false",
            metadata={"battery_replaced_at":"1700000000"}, last_tile_state=None),NOW,ID))
        obj = dict(DETAIL, product="DUTCH1", archetype="WALLET", is_lost=False)
        info = extract_device_info(obj,NOW,ID)
        self.assertNotIn("model",info)
        self.assertEqual(info["family"],"Wallet")
        self.assertNotIn("lost",info)
        self.assertNotIn("lostAt",info)
        obj = dict(DETAIL,last_tile_state={"tile_uuid":"ffffffffffffffff","is_lost":True})
        self.assertNotIn("lost",extract_device_info(obj,NOW,ID))

    def test_only_verified_owner_inventory_or_map(self):
        row = owner.inventory_row(ID,[ID],SUBJECT,DETAIL)
        self.assertEqual(row["deviceInfo"]["model"], "Tile Pro")
        self.assertNotIn("deviceInfo", owner.inventory_row(ID,[ID],OTHER,DETAIL))
        self.assertNotIn("deviceInfo", owner.inventory_row(ID,[ID],None,DETAIL))
        digest = m.owner_subject_digest(SUBJECT,CLIENT)
        row = m.parse_device_info(ID,DETAIL,NOW,[ID],CLIENT,digest)
        self.assertEqual(row["deviceInfo"]["model"],"Tile Pro")
        self.assertNotIn(SUBJECT,json.dumps(row))
        for subject in (OTHER,None):
            self.assertIsNone(m.parse_device_info(ID,DETAIL,NOW,[ID],CLIENT,
                                                        m.owner_subject_digest(subject,CLIENT)))
        self.assertIsNone(m.parse_device_info(ID,DETAIL,NOW,[],CLIENT,digest))
        self.assertIsNone(m.parse_device_info(ID,dict(DETAIL,owned=False),NOW,[ID],CLIENT,digest))

    def test_old_session_still_valid_new_digest_session_bound(self):
        legacy={"clientUuid":CLIENT,"cookie":"session=synthetic","expiresAt":NOW+1}
        self.assertEqual(m.parse_session(legacy,NOW),legacy)
        digest=m.owner_subject_digest(SUBJECT,CLIENT)
        self.assertEqual(len(digest),64)
        self.assertNotIn(SUBJECT,digest)
        self.assertNotEqual(digest,m.owner_subject_digest(SUBJECT,OTHER))
        expanded=dict(legacy,ownerSubjectDigest=digest)
        self.assertEqual(m.parse_session(expanded,NOW),expanded)
        self.assertEqual(m.parse_session(dict(legacy,ownerSubjectDigest=SUBJECT),NOW),legacy)

if __name__ == "__main__":
    unittest.main()
