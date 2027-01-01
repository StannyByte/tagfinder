"""Unit and in-memory GATT tests; absolutely no hardware/network."""
import asyncio
import hashlib
import hmac
import unittest
from contextlib import suppress
from sim_tile import (
    SyntheticCollar, FixtureError, FIXTURE_KEY, FIXTURE_ADDRESS,
    COMMAND, REPLY, FEED, SERVICE_DATA, PRIVATE_SERVICE_DATA, PRIVATE_FIXTURE_ADDRESS, adv_data, scan_response_data, install_gatt,
)

# Independent client-side reference, deliberately separate from fixture methods.
def derive(challenge: bytes, remote: bytes, cid: int, token: bytes) -> bytes:
    data = challenge + remote + bytes([cid]) + token
    return hmac.new(FIXTURE_KEY, data.ljust(32, b"\x00"), hashlib.sha256).digest()[:16]

def mac(key: bytes, sequence: int, direction: int, payload: bytes) -> bytes:
    frame = sequence.to_bytes(8, "little") + bytes([direction, len(payload)]) + payload
    return hmac.new(key, frame.ljust(32, b"\x00"), hashlib.sha256).digest()[:4]

class Client:
    def __init__(self, exchange):
        self.exchange = exchange
        self.key = b""
        self.cid = 0
        self.tx = self.rx = 0
        self.timed_song = False

    async def open(self, token: bytes, challenge: bytes):
        answer = await self.exchange(b"\0" + token + b"\x14" + challenge)
        assert answer[:6] == b"\0" + token + b"\x15"
        remote, proof = answer[6:16], answer[16:20]
        expected = hmac.new(FIXTURE_KEY, challenge.ljust(16,b"\0") + remote.ljust(16,b"\0"), hashlib.sha256).digest()[4:8]
        assert hmac.compare_digest(proof, expected)
        answer = await self.exchange(b"\0" + token + b"\x10" + challenge)
        assert answer[:6] == b"\0" + token + b"\x12"
        self.cid = answer[6]
        self.key = derive(challenge, answer[7:20], self.cid, token)
        ready = await self.command(b"\x12\x13")
        assert ready[:1] == b"\x01"
        payload = ready[1:]
        self.timed_song = len(payload) >= 10 and bool(payload[9] & 0x02)
        return payload

    def encode(self, payload: bytes):
        self.tx += 1
        return bytes([self.cid]) + payload + mac(self.key,self.tx,1,payload)

    async def command(self, payload: bytes):
        answer = await self.exchange(self.encode(payload))
        return self.decode(answer)

    def decode(self, answer: bytes | None):
        if answer is None:
            return None
        self.rx += 1
        assert answer[0] == self.cid
        msg = answer[1:-4]
        assert hmac.compare_digest(answer[-4:], mac(self.key,self.rx,0,msg)), "bad response MIC"
        return msg

TOKEN = bytes.fromhex("10203040")
CHALLENGE = bytes(range(14))

class ProtocolTests(unittest.IsolatedAsyncioTestCase):
    async def test_ring_stop_across_sessions(self):
        fixture=SyntheticCollar(random_bytes=lambda n: bytes(range(n)))
        async def one(data): return fixture.receive(1,data)
        c=Client(one); await c.open(TOKEN,CHALLENGE)
        self.assertEqual(await c.command(b"\x05\x02\x01\x03"), b"\x07\x02")
        self.assertTrue(fixture.ringing)
        self.assertIsNone(await c.command(b"\x11\x00"))
        fixture.disconnected(1)
        async def two(data): return fixture.receive(2,data)
        d=Client(two); await d.open(b"new!",CHALLENGE[::-1])
        self.assertEqual(await d.command(b"\x05\x03"),b"\x07\x03")
        self.assertFalse(fixture.ringing);self.assertEqual((fixture.rings,fixture.stops),(1,1))

    async def test_reject_bad_owner_mic(self):
        fixture=SyntheticCollar()
        async def one(data): return fixture.receive(1,data)
        c=Client(one); await c.open(TOKEN,CHALLENGE)
        with self.assertRaises(FixtureError):
            fixture.receive(1,bytes([c.cid])+b"\x05\x02\x01\x03"+b"\0"*4)
        self.assertFalse(fixture.ringing)

    async def test_missing_ack_is_not_stop(self):
        fixture=SyntheticCollar("drop-ring-ack")
        async def one(data): return fixture.receive(1,data)
        c=Client(one); await c.open(TOKEN,CHALLENGE)
        self.assertIsNone(await c.command(b"\x05\x02\x01\x03"))
        self.assertTrue(fixture.ringing)
        self.assertEqual(await c.command(b"\x05\x03"),b"\x07\x03")
        self.assertFalse(fixture.ringing)

    async def test_corrupt_stop_ack_is_not_confirmed(self):
        fixture=SyntheticCollar("corrupt-stop-mic")
        async def one(data): return fixture.receive(1,data)
        c=Client(one); await c.open(TOKEN,CHALLENGE)
        await c.command(b"\x05\x02\x01\x03")
        with self.assertRaisesRegex(AssertionError,"bad response MIC"):
            await c.command(b"\x05\x03")
        self.assertFalse(fixture.ringing)  # physical state vs unconfirmed response

    async def test_refused_stop_remains_ringing(self):
        fixture=SyntheticCollar("refuse-stop")
        async def one(data):return fixture.receive(1,data)
        c=Client(one);await c.open(TOKEN,CHALLENGE)
        await c.command(b"\x05\x02\x01\x03")
        self.assertEqual(await c.command(b"\x05\x03"),b"\x07\x20")
        self.assertTrue(fixture.ringing)

    async def test_timed_ready_actual_payload_position_and_retained_nonces(self):
        fixture = SyntheticCollar(timed_song=True)
        async def one(data): return fixture.receive(1, data)
        c = Client(one)
        payload = await c.open(TOKEN, CHALLENGE)
        self.assertEqual(len(payload), 10)
        self.assertEqual(payload[9] & 0x02, 2)
        self.assertTrue(c.timed_song)
        self.assertEqual(await c.command(b"\x05\x02\x01\x03\x0f"), b"\x07\x02")
        self.assertTrue(fixture.ringing)
        self.assertEqual(await c.command(b"\x05\x03"), b"\x07\x03")
        self.assertFalse(fixture.ringing)
        self.assertEqual((fixture.rings, fixture.stops), (1, 1))
        # READY, Ring, Stop each consume the next independent nonce on one link.
        self.assertEqual((c.tx, c.rx), (3, 3))
        self.assertEqual((fixture.sessions[1].rx, fixture.sessions[1].tx), (3, 3))

    async def test_legacy_rejects_duration_and_timed_rejects_wrong_or_missing_duration(self):
        for timed, wrong in [
            (False, (b"\x05\x02\x01\x03\x0f",)),
            (True, (b"\x05\x02\x01\x03", b"\x05\x02\x01\x03\x0e",
                    b"\x05\x02\x01\x03\x10", b"\x05\x02\x01\x03\x0f\x00")),
        ]:
            with self.subTest(timed=timed):
                fixture = SyntheticCollar(timed_song=timed)
                async def one(data): return fixture.receive(1, data)
                c = Client(one)
                payload = await c.open(TOKEN, CHALLENGE)
                self.assertEqual(c.timed_song, timed)
                if not timed: self.assertLess(len(payload), 10)
                for command in wrong:
                    with self.assertRaises(FixtureError):
                        await c.command(command)
                self.assertFalse(fixture.ringing)
                self.assertEqual(fixture.rings, 0)
                valid = b"\x05\x02\x01\x03" + (b"\x0f" if timed else b"")
                self.assertEqual(await c.command(valid), b"\x07\x02")
                self.assertEqual(await c.command(b"\x05\x03"), b"\x07\x03")

    async def test_link_loss_fixture_rejects_replayed_ring(self):
        fixture = SyntheticCollar("disconnect-after-ring", timed_song=True)
        async def one(data): return fixture.receive(1, data)
        c = Client(one); await c.open(TOKEN, CHALLENGE)
        await c.command(b"\x05\x02\x01\x03\x0f")
        fixture.disconnected(1)
        self.assertTrue(fixture.ringing)
        async def two(data): return fixture.receive(2, data)
        d = Client(two); await d.open(b"new!", CHALLENGE[::-1])
        with self.assertRaisesRegex(FixtureError, "replay"):
            await d.command(b"\x05\x02\x01\x03\x0f")
        self.assertEqual((fixture.rings, fixture.ring_attempts), (1, 2))
        self.assertEqual(await d.command(b"\x05\x03"), b"\x07\x03")
        self.assertFalse(fixture.ringing)

    async def test_optional_timer_is_finite_and_stale_timer_cannot_stop_next_ring(self):
        with self.assertRaises(ValueError):
            SyntheticCollar(simulate_timer=True)
        fixture = SyntheticCollar(timed_song=True, simulate_timer=True)
        self.addCleanup(fixture.cancel_timer)
        async def one(data): return fixture.receive(1, data)
        c = Client(one); await c.open(TOKEN, CHALLENGE)
        begin = asyncio.get_running_loop().time()
        await c.command(b"\x05\x02\x01\x03\x0f")
        self.assertIsNotNone(fixture._timer)
        self.assertGreaterEqual(fixture._timer.when() - begin, 15)
        self.assertLess(fixture._timer.when() - begin, 16)
        # Run scheduled callback deterministically (no 15-second sleep).
        fixture.expire_timer(1)
        self.assertFalse(fixture.ringing)
        self.assertEqual((fixture.rings, fixture.stops, fixture.expirations), (1, 0, 1))
        await c.command(b"\x05\x02\x01\x03\x0f")
        fixture.expire_timer(1)
        self.assertTrue(fixture.ringing)  # the old timer cannot stop Ring 2
        await c.command(b"\x05\x03")
        self.assertIsNone(fixture._timer)
        fixture.expire_timer(2)
        self.assertEqual(fixture.expirations, 1)
        self.assertFalse(fixture.ringing)

class TkaFixtureTests(unittest.IsolatedAsyncioTestCase):
    async def open_fixture(self, mode, **options):
        fixture = SyntheticCollar(tka_mode=mode, **options)
        async def exchange(data):
            return fixture.receive(1, data)
        c = Client(exchange)
        payload = await c.open(TOKEN, CHALLENGE)
        return fixture, c, payload

    async def test_idle_tka_checks_are_signed_and_ack_has_no_protocol_response(self):
        fixture, c, payload = await self.open_fixture("valid", tka_checks=3)
        self.assertEqual((len(payload), payload[1], payload[2]), (8, 8, 2))
        self.assertEqual((c.tx, c.rx), (1, 1))
        for i in range(3):
            self.assertEqual(c.decode(fixture.emit_tka(1)), b"\x0a\x03")
            self.assertIsNone(await c.command(b"\x08\x03"))
            self.assertEqual(fixture.tka_acks, i+1)
            self.assertEqual((c.tx, c.rx), (i+2, i+2))
        self.assertIsNone(fixture.emit_tka(1))
        self.assertEqual(await c.command(b"\x05\x02\x01\x03"), b"\x07\x02")
        self.assertEqual(await c.command(b"\x05\x03"), b"\x07\x03")
        self.assertEqual((fixture.rings, fixture.stops), (1, 1))

    async def test_reject_wrong_nonce_or_ack_without_check(self):
        fixture, c, _ = await self.open_fixture("valid")
        with self.assertRaisesRegex(FixtureError, "unsolicited"):
            await c.command(b"\x08\x03")
        self.assertIsNotNone(fixture.emit_tka(1))
        frame = c.encode(b"\x08\x03")
        # Replay the immediately preceding command frame (wrong sequence).
        previous = bytes([c.cid]) + b"\x08\x03" + mac(c.key, c.tx-1, 1, b"\x08\x03")
        with self.assertRaisesRegex(FixtureError, "MIC"):
            fixture.receive(1, previous)
        self.assertIsNone(fixture.receive(1, frame))
        self.assertEqual(fixture.tka_acks, 1)
        with self.assertRaisesRegex(FixtureError, "MIC"):
            fixture.receive(1, frame)

    async def test_faults_are_not_acknowledged_or_operational_success(self):
        for mode, expected in (("bad-mic", None), ("unknown", b"\x0a\x7f"), ("close", b"\x13\x02")):
            with self.subTest(mode=mode):
                fixture, c, _ = await self.open_fixture(mode)
                frame = fixture.emit_tka(1)
                if expected is None:
                    with self.assertRaisesRegex(AssertionError, "bad response MIC"):
                        c.decode(frame)
                else:
                    self.assertEqual(c.decode(frame), expected)
                self.assertIsNone(fixture.emit_tka(1))
                with self.assertRaisesRegex(FixtureError, "invalid TKA"):
                    await c.command(b"\x08\x03")
                with self.assertRaisesRegex(FixtureError, "invalidated"):
                    await c.command(b"\x05\x02\x01\x03")
                self.assertEqual((fixture.tka_acks, fixture.rings, fixture.stops), (0, 0, 0))

    async def test_interleaved_heartbeat_not_operational_ack(self):
        fixture, c, payload = await self.open_fixture("interleaved", timed_song=True)
        self.assertEqual((payload[2], payload[9]), (2, 2))
        # Real synthetic Ring applied, but no operational ACK yet.
        self.assertEqual(await c.command(b"\x05\x02\x01\x03\x0f"), b"\x0a\x03")
        self.assertTrue(fixture.ringing)
        self.assertEqual(await c.command(b"\x08\x03"), b"\x07\x02")
        self.assertEqual(await c.command(b"\x05\x03"), b"\x07\x03")
        self.assertFalse(fixture.ringing)
        self.assertEqual((fixture.rings, fixture.stops, fixture.tka_acks), (1, 1, 1))
        self.assertEqual((c.tx, c.rx), (4, 4))

    async def test_off_no_unexpected_heartbeat(self):
        fixture, c, payload = await self.open_fixture("off")
        self.assertEqual(payload, b"")
        self.assertIsNone(fixture.emit_tka(1))
        with self.assertRaisesRegex(FixtureError,"unsolicited"):
            await c.command(b"\x08\x03")

class VirtualGattTests(unittest.IsolatedAsyncioTestCase):
    async def test_real_bumble_gatt_in_memory(self):
        await self.run_virtual_gatt(0)

    async def test_private_id_bumble_gatt_in_memory(self):
        await self.run_virtual_gatt(2)

    async def test_legacy_retained_ring_stop_in_memory(self):
        await self.run_virtual_gatt(0, retained=True)

    async def test_timed_retained_ring_stop_in_memory(self):
        await self.run_virtual_gatt(2, timed_song=True, retained=True)

    async def test_loss_then_stop_only_new_owner_session_in_memory(self):
        await self.run_virtual_gatt(2, timed_song=True, inject_loss=True)

    async def test_tka_idle_over_in_memory_gatt(self):
        await self.run_virtual_gatt(0, retained=True, tka_mode="valid")

    async def test_tka_interleaved_over_in_memory_gatt(self):
        await self.run_virtual_gatt(2, retained=True, timed_song=True, tka_mode="interleaved")

    async def run_virtual_gatt(self, identity_version, *, timed_song=False, retained=False, inject_loss=False, tka_mode="off"):
        address = FIXTURE_ADDRESS if identity_version == 0 else PRIVATE_FIXTURE_ADDRESS
        service_data = SERVICE_DATA if identity_version == 0 else PRIVATE_SERVICE_DATA
        from bumble.controller import Controller
        from bumble.device import Device, Peer
        from bumble.hci import Address
        from bumble.core import UUID, AdvertisingData
        from bumble.link import LocalLink
        link=LocalLink()
        peripheral_hci=Controller("fixture-peripheral",link=link)
        central_hci=Controller("fixture-central",link=link)
        peripheral=Device.with_hci("Test Tracker",Address(address),peripheral_hci,peripheral_hci)
        central=Device.with_hci("Synthetic Central",Address("C0:11:22:33:44:56"),central_hci,central_hci)
        fixture=SyntheticCollar("disconnect-after-ring" if inject_loss else "normal", timed_song=timed_song, tka_mode=tka_mode)
        install_gatt(peripheral,fixture)
        advertising=adv_data(identity_version)
        self.assertLessEqual(len(advertising),31)
        self.assertIsNotNone(AdvertisingData.from_bytes(advertising))
        await asyncio.wait_for(peripheral.power_on(),5)
        await asyncio.wait_for(central.power_on(),5)
        await peripheral.start_advertising(auto_restart=True,advertising_data=advertising,scan_response_data=scan_response_data(),advertising_interval_min=80,advertising_interval_max=100)
        # Real virtual advertisement discovery, no host radio.
        seen=asyncio.Queue()
        @central.on("advertisement")
        def on_advertisement(advertisement):
            if advertisement.address == Address(address):
                seen.put_nowait(advertisement)
        await central.start_scanning(active=True)
        try:
            while True:
                announced=await asyncio.wait_for(seen.get(),3)
                raw=AdvertisingData.from_bytes(announced.data_bytes)
                if raw.get(AdvertisingData.SERVICE_DATA_16_BIT_UUID,raw=True)==b"\xed\xfe"+service_data:
                    self.assertTrue(announced.is_connectable)
                    break
        finally:
            await central.stop_scanning()
        async def open_session(token, challenge):
            conn = await central.connect(Address(address), timeout=5)
            peer = Peer(conn)
            await asyncio.wait_for(peer.discover_all(), 5)
            cmd = peer.get_characteristics_by_uuid(UUID(COMMAND))[0]
            rsp = peer.get_characteristics_by_uuid(UUID(REPLY))[0]
            queue = asyncio.Queue()
            await rsp.subscribe(queue.put_nowait)
            async def exchange(data):
                await cmd.write_value(data, with_response=False)
                return await asyncio.wait_for(queue.get(), 2)
            client = Client(exchange)
            await client.open(token, challenge)
            self.assertEqual(client.timed_song, timed_song)
            return conn, client, cmd, queue

        async def close_if_connected(conn):
            if central.lookup_connection(conn.handle) is conn:
                await conn.disconnect()

        play = b"\x05\x02\x01\x03" + (b"\x0f" if timed_song else b"")
        conn, client, cmd, queue = await open_session(TOKEN, CHALLENGE)
        lost = asyncio.Event()
        @conn.on("disconnection")
        def on_loss(*_): lost.set()
        try:
            if tka_mode == "valid":
                begin = asyncio.get_running_loop().time()
                self.assertEqual(client.decode(await asyncio.wait_for(queue.get(), 7)), b"\x0a\x03")
                self.assertGreaterEqual(asyncio.get_running_loop().time()-begin, 4.8)
                await cmd.write_value(client.encode(b"\x08\x03"), with_response=False)
                # Verify no invented TKA protocol ACK on the virtual link.
                with self.assertRaises(asyncio.TimeoutError):
                    await asyncio.wait_for(queue.get(), 0.2)
                self.assertEqual(fixture.tka_acks, 1)
            first = await client.command(play)
            if tka_mode == "interleaved":
                self.assertEqual(first, b"\x0a\x03")
                self.assertEqual(await client.command(b"\x08\x03"), b"\x07\x02")
            else:
                self.assertEqual(first, b"\x07\x02")
            self.assertTrue(fixture.ringing)
            if retained:
                self.assertEqual(await client.command(b"\x05\x03"), b"\x07\x03")
                self.assertEqual((client.tx, client.rx), (3, 3) if tka_mode == "off" else (4, 4))
            elif inject_loss:
                # Real virtual peripheral disconnects after successful Ring ACK.
                # No caller-initiated disconnect or channel-close occurs first.
                await asyncio.wait_for(lost.wait(), 3)
                self.assertTrue(fixture.ringing)
                self.assertNotIn(conn.handle, fixture.sessions)
        finally:
            await close_if_connected(conn)
        if not retained:
            self.assertTrue(fixture.ringing)
            second, stop, _, _ = await open_session(b"new!", CHALLENGE[::-1])
            try:
                self.assertEqual(await stop.command(b"\x05\x03"), b"\x07\x03")
                self.assertEqual((stop.tx, stop.rx), (2, 2))
            finally:
                await close_if_connected(second)
        self.assertFalse(fixture.ringing)
        self.assertEqual((fixture.rings, fixture.ring_attempts, fixture.stops), (1, 1, 1))
