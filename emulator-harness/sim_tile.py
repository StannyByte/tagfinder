"""Synthetic-only Tile GATT fixture for Android Emulator Netsim.

No real tracker credentials, host-controller transports, authentication services, or audio.
The fixture models the Android client's expected response MIC semantics; this is NOT
evidence of an actual Tile's undocumented inbound MIC behaviour.
"""
from __future__ import annotations

import argparse
import asyncio
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import hmac
import json
import logging
import secrets
from typing import Callable

FIXTURE_ID = "0011223344556677"
FIXTURE_NAME = "Test Tracker"
FIXTURE_ADDRESS = "C0:11:22:33:44:55"
PRIVATE_FIXTURE_ADDRESS = "DA:FE:ED:00:00:02"  # deliberately not a legacy identity address
FIXTURE_KEY = bytes(range(16))  # public, synthetic, debug-only test vector
FEED = "0000feed-0000-1000-8000-00805f9b34fb"
COMMAND = "9d410018-35d6-f4dd-ba60-e7bd8dc491c0"
REPLY = "9d410019-35d6-f4dd-ba60-e7bd8dc491c0"
SERVICE_DATA = bytes.fromhex("0000" + FIXTURE_ID)
# Independent known-answer synthetic private identity (counter 123).
PRIVATE_SERVICE_DATA = bytes.fromhex("0200021005b27b53b214")
TEST_DURATION_SECONDS = 15
# READY opcode 0x01 is followed by its payload; feature bit 1 at payload[9].
TIMED_READY = b"\x01" + bytes(9) + b"\x02"
LEGACY_READY = b"\x01"
TKA_MODES = ("off", "valid", "bad-mic", "unknown", "close", "interleaved")
CASES = ("normal", "drop-ring-ack", "corrupt-stop-mic", "refuse-stop", "disconnect-after-ring")

def event(name: str, **fields: object) -> None:
    print(json.dumps({
        "synthetic": True, "fixture": "sim-tracker-01",
        "utc": datetime.now(timezone.utc).isoformat(),
        "event": name, **fields,
    }), flush=True)

class FixtureError(ValueError):
    """No raw frames, secrets or peer addresses in exceptions/log messages."""

def padded_hmac(key: bytes, data: bytes) -> bytes:
    return hmac.new(key, data[:32].ljust(32, b"\0"), hashlib.sha256).digest()

def directional_mic(key: bytes, nonce: int, direction: int, message: bytes) -> bytes:
    return padded_hmac(key, nonce.to_bytes(8, "little") + bytes((direction, len(message))) + message)[:4]

def connectionless(token: bytes, code: int, data: bytes = b"") -> bytes:
    return b"\x00" + token + bytes((code,)) + data

def tps_crc16(data: bytes) -> int:
    """Synthetic TPS block CRC (reflected 0x8408, zero init, no final xor)."""
    crc = 0
    for byte in data:
        value = (byte ^ crc) & 0xFF
        for _ in range(8):
            value = ((value >> 1) ^ 0x8408) if (value & 1) else (value >> 1)
        crc = ((crc >> 8) ^ value) & 0xFFFF
    return crc

@dataclass
class Session:
    token: bytes
    challenge: bytes
    cid: int = 0
    key: bytes = b""
    rx: int = 0
    tx: int = 0
    ready: bool = False
    tka_pending: bool = False
    tka_faulted: bool = False
    tka_injected: int = 0
    pending_operation: tuple[bytes, bool] | None = None

class SyntheticCollar:
    def __init__(
        self, case: str = "normal", random_bytes: Callable[[int], bytes] = secrets.token_bytes,
        *, timed_song: bool = False, simulate_timer: bool = False,
        tka_mode: str = "off", tka_checks: int = 1, tps_song: bool = False,
    ):
        if case not in CASES:
            raise ValueError("Unknown test case")
        if simulate_timer and not timed_song:
            raise ValueError("Synthetic timer requires timed-song capability")
        if tka_mode not in TKA_MODES or not 1 <= tka_checks <= 3:
            raise ValueError("Unknown TKA mode or invalid check count")
        self.tka_mode = tka_mode
        self.tka_checks = tka_checks
        self.tka_acks = 0
        self.case = case
        self.random_bytes = random_bytes
        self.timed_song = timed_song
        self.simulate_timer = simulate_timer
        self.tps_song = tps_song
        self.tps_total = 0
        self.tps_done = 0
        self.tps_blocks = 0
        self.tps_buffer = bytearray()
        self.sessions: dict[int, Session] = {}
        self.ringing = False
        self.rings = 0
        self.ring_attempts = 0
        self.stops = 0
        self.expirations = 0
        self._timer: asyncio.TimerHandle | None = None

    def disconnected(self, connection_id: int) -> None:
        self.sessions.pop(connection_id, None)
        event("DISCONNECTED", ringing=self.ringing)

    def cancel_timer(self) -> None:
        if self._timer is not None:
            self._timer.cancel()
            self._timer = None

    def start_timer(self) -> None:
        self.cancel_timer()
        if self.simulate_timer:
            self._timer = asyncio.get_running_loop().call_later(TEST_DURATION_SECONDS, self.expire_timer, self.rings)

    def expire_timer(self, ring_number: int) -> None:
        if not self.simulate_timer or not self.ringing or ring_number != self.rings:
            return  # stale timer must not affect a newer Ring
        self.cancel_timer()
        self.ringing = False
        self.expirations += 1
        event("TIMER_EXPIRED", ringing=False, duration_seconds=TEST_DURATION_SECONDS, count=self.expirations)

    def response(self, session: Session, data: bytes, corrupt: bool = False) -> bytes:
        session.tx += 1
        tag = directional_mic(session.key, session.tx, 0, data)
        if corrupt:
            tag = bytes([tag[0] ^ 1]) + tag[1:]
        return bytes([session.cid]) + data + tag

    def ready_message(self) -> bytes:
        # Preserve historical default fixture exactly; TKA/TPS modes use the
        # full documented READY capability layout (MPS, features, broadcast nonce).
        if self.tps_song:
            payload = bytearray(10 if self.timed_song else 8)
            payload[0] = 0x13
            payload[1] = 0x08  # ordinary Song
            payload[3] = 0x02  # TPS
            if self.timed_song:
                payload[9] = 0x02
            return b"\x01" + bytes(payload)
        if self.tka_mode == "off":
            return TIMED_READY if self.timed_song else LEGACY_READY
        payload = bytearray(10 if self.timed_song else 8)
        payload[0] = 0x13
        payload[1] = 0x08  # ordinary Song feature
        payload[2] = 0x02  # TKA feature byte 1, bit 1
        if self.timed_song:
            payload[9] = 0x02
        return b"\x01" + bytes(payload)

    def emit_tka(self, connection_id: int) -> bytes | None:
        """Synthetic peer-originated next-RX notification; no actual radio."""
        session = self.sessions.get(connection_id)
        if (self.tka_mode == "off" or not session or not session.ready
                or session.tka_pending or session.tka_faulted
                or session.tka_injected >= self.tka_checks):
            return None
        session.tka_injected += 1
        if self.tka_mode in ("valid", "interleaved"):
            session.tka_pending = True
            event("TKA_CHECK_SENT", count=session.tka_injected)
            return self.response(session, b"\x0a\x03")
        session.tka_faulted = True
        event("TKA_FAULT_SENT", kind=self.tka_mode)
        if self.tka_mode == "bad-mic":
            return self.response(session, b"\x0a\x03", corrupt=True)
        if self.tka_mode == "close":
            return self.response(session, b"\x13\x02")
        return self.response(session, b"\x0a\x7f")

    def operational_reply(self, connection_id: int, session: Session, message: bytes,
                          corrupt: bool = False) -> bytes:
        if self.tka_mode == "interleaved" and not session.tka_injected:
            if session.pending_operation is not None:
                raise FixtureError("unexpected second pending operation")
            session.pending_operation = (message, corrupt)
            check = self.emit_tka(connection_id)
            if check is None:
                raise FixtureError("failed to inject interleaved check")
            return check
        return self.response(session, message, corrupt=corrupt)

    def receive(self, connection_id: int, data: bytes) -> bytes | None:
        if not data:
            raise FixtureError("empty frame")
        if data[0] == 0:
            if len(data) < 6:
                raise FixtureError("short connectionless frame")
            token, code, payload = data[1:5], data[5], data[6:]
            if code == 0x14 and len(payload) == 14:
                # Test-only owner-key identity response with a fresh challenge.
                self.sessions[connection_id] = Session(token, payload)
                remote = self.random_bytes(10)
                sres = hmac.new(FIXTURE_KEY, payload.ljust(16, b"\0") + remote.ljust(16, b"\0"), hashlib.sha256).digest()[4:8]
                event("CHALLENGE_RESPONSE")
                return connectionless(token, 0x15, remote + sres)
            session = self.sessions.get(connection_id)
            if code != 0x10 or session is None or token != session.token or payload != session.challenge or session.cid:
                raise FixtureError("unexpected channel-open request")
            remote = self.random_bytes(13)
            session.cid = 0x41
            session.key = padded_hmac(FIXTURE_KEY, session.challenge + remote + bytes((session.cid,)) + token)[:16]
            event("CHANNEL_OPEN")
            return connectionless(token, 0x12, bytes((session.cid,)) + remote)
        session = self.sessions.get(connection_id)
        if session is None or not session.cid or data[0] != session.cid or not 6 <= len(data) <= 27:
            raise FixtureError("unknown channel or malformed frame")
        message, tag = data[1:-4], data[-4:]
        if not hmac.compare_digest(tag, directional_mic(session.key, session.rx + 1, 1, message)):
            found = next((n for n in range(1, 32)
                          if hmac.compare_digest(tag, directional_mic(session.key, n, 1, message))), None)
            event("BAD_CLIENT_MIC", expected=session.rx + 1, found=found,
                  prefix=message[:2].hex())
            raise FixtureError("invalid client MIC")
        session.rx += 1
        if message == b"\x12\x13" and not session.ready:
            session.ready = True
            event("OWNER_PROOF_ACCEPTED", timed_song=self.timed_song, tka=self.tka_mode != "off")
            return self.response(session, self.ready_message())
        if not session.ready:
            raise FixtureError("channel not ready")
        if self.tps_song and len(message) >= 5 and message[:3] == b"\x05\x04\x01":
            self.tps_total = message[3] | (message[4] << 8)
            self.tps_done = 0
            self.tps_blocks = 0
            self.tps_buffer = bytearray()
            event("TPS_PROGRAM_READY", total_bytes=self.tps_total, block_size=64)
            return self.response(session, b"\x07\x04\x40\x00")
        if self.tps_song and len(message) >= 2 and message[:2] == b"\x05\x05" and self.tps_total:
            self.tps_buffer.extend(message[2:])
            block_len = min(64, self.tps_total - self.tps_done)
            expected = block_len + 2
            if len(self.tps_buffer) > expected:
                raise FixtureError("TPS block overflow")
            if len(self.tps_buffer) < expected:
                return None
            block = bytes(self.tps_buffer[:block_len])
            declared = self.tps_buffer[block_len] | (self.tps_buffer[block_len + 1] << 8)
            if tps_crc16(block) != declared:
                event("TPS_CRC_FAILED", block=self.tps_blocks)
                return self.response(session, b"\x07\x20\x0a")
            self.tps_done += block_len
            self.tps_blocks += 1
            self.tps_buffer = bytearray()
            if self.tps_done >= self.tps_total:
                event("TPS_COMPLETE", blocks=self.tps_blocks, total_bytes=self.tps_done)
                return self.response(session, b"\x07\x06")
            event("TPS_BLOCK_OK", block=self.tps_blocks, done=self.tps_done)
            return self.response(session, b"\x07\x05")
        if message == b"\x08\x03":
            if not session.tka_pending or session.tka_faulted:
                raise FixtureError("unsolicited or invalid TKA acknowledgement")
            session.tka_pending = False
            self.tka_acks += 1
            event("TKA_ACK_VERIFIED", count=self.tka_acks)
            # No extra protocol ACK for TKA. Only an already-pending independent
            # operational response may be released in the interleaving mode.
            if session.pending_operation is not None:
                pending, corrupt = session.pending_operation
                session.pending_operation = None
                return self.response(session, pending, corrupt=corrupt)
            return None
        if session.tka_faulted and message != b"\x11\x00":
            raise FixtureError("channel invalidated by synthetic fault")
        if message[:3] == b"\x05\x02\x01":
            self.ring_attempts += 1
            if len(message) != (5 if self.timed_song else 4) or message[3] not in (1, 2, 3):
                raise FixtureError("invalid play-song capability/shape")
            if self.timed_song and message[4] != TEST_DURATION_SECONDS:
                raise FixtureError("invalid timed-song duration")
            if self.case == "disconnect-after-ring" and self.rings:
                event("RING_REPLAY_REJECTED", ringing=self.ringing, attempts=self.ring_attempts)
                raise FixtureError("Ring replay rejected; Stop only after fault")
            self.ringing = True
            self.rings += 1
            self.start_timer()
            event("RING_APPLIED", ringing=True, count=self.rings, attempts=self.ring_attempts,
                  duration_seconds=TEST_DURATION_SECONDS if self.timed_song else None,
                  acknowledgement=self.case != "drop-ring-ack")
            if self.case == "drop-ring-ack":
                return None
            return self.operational_reply(connection_id, session, b"\x07\x02")
        if message == b"\x05\x03":
            if self.case == "refuse-stop":
                event("STOP_REFUSED", ringing=self.ringing)
                return self.response(session, b"\x07\x20")
            self.cancel_timer()
            self.ringing = False
            self.stops += 1
            event("STOP_APPLIED", ringing=False, count=self.stops, valid_mic=self.case != "corrupt-stop-mic")
            return self.operational_reply(connection_id, session, b"\x07\x03", corrupt=self.case == "corrupt-stop-mic")
        if message == b"\x11\x00":
            self.sessions.pop(connection_id, None)
            event("CHANNEL_CLOSED", ringing=self.ringing)
            return None
        raise FixtureError("unsupported synthetic command")

def adv_data(identity_version: int = 0) -> bytes:
    from bumble.core import AdvertisingData
    return bytes(AdvertisingData([
        (AdvertisingData.FLAGS, b"\x06"),
        (AdvertisingData.COMPLETE_LIST_OF_16_BIT_SERVICE_CLASS_UUIDS, b"\xed\xfe"),
        (AdvertisingData.SERVICE_DATA_16_BIT_UUID, b"\xed\xfe" + (SERVICE_DATA if identity_version == 0 else PRIVATE_SERVICE_DATA)),
    ]))

def scan_response_data() -> bytes:
    from bumble.core import AdvertisingData
    return bytes(AdvertisingData([(AdvertisingData.COMPLETE_LOCAL_NAME, b"Test Tracker")]))


def install_gatt(device, collar: SyntheticCollar) -> None:
    from bumble.gatt import Characteristic, CharacteristicValue, Service, Attribute
    reply = Characteristic(REPLY, Characteristic.Properties.NOTIFY, Attribute.Permissions.READABLE, b"")
    async def disconnect_after_ack(connection):
        # Small interval lets the Android client observe its real signed ACK and
        # retain the authenticated channel. Inject an unexpected transport loss
        # while synthetic ringing remains active, never another Ring.
        await asyncio.sleep(0.75)
        if (device.lookup_connection(connection.handle) is not connection
                or connection.handle not in collar.sessions or not collar.ringing):
            event("LINK_LOSS_NOT_INJECTED", reason="channel no longer active")
            return
        event("INJECT_LINK_LOSS", ringing=True)
        try:
            await connection.disconnect()
        except asyncio.CancelledError:
            raise
        except Exception:
            event("LINK_LOSS_INJECTION_FAILED")

    async def send_scheduled_tka(connection, session):
        # Exactly 5s after READY, optional subsequent 5s intervals, bounded.
        # Old task must never emit on a new/reused handle/session.
        for _ in range(collar.tka_checks):
            await asyncio.sleep(5)
            if (device.lookup_connection(connection.handle) is not connection
                    or collar.sessions.get(connection.handle) is not session):
                return
            frame = collar.emit_tka(connection.handle)
            if frame is None:
                return
            try:
                await device.notify_subscriber(connection, reply, frame)
            except asyncio.CancelledError:
                raise
            except Exception:
                event("TKA_NOTIFY_FAILED")
                return

    async def on_write(connection, value: bytes):
        try:
            prior_rings = collar.rings
            prior_ready = bool(collar.sessions.get(connection.handle) and collar.sessions[connection.handle].ready)
            out = collar.receive(connection.handle, bytes(value))
            if out is not None:
                await device.notify_subscriber(connection, reply, out)
            session = collar.sessions.get(connection.handle)
            if (not prior_ready and session and session.ready
                    and collar.tka_mode not in ("off", "interleaved")):
                asyncio.create_task(send_scheduled_tka(connection, session))
            if collar.case == "disconnect-after-ring" and collar.rings > prior_rings:
                asyncio.create_task(disconnect_after_ack(connection))
        except FixtureError as exc:
            event("REJECTED", reason=str(exc))
    command = Characteristic(
        COMMAND,
        Characteristic.Properties.WRITE_WITHOUT_RESPONSE,
        Attribute.Permissions.WRITEABLE,
        CharacteristicValue(write=on_write),
    )
    device.add_service(Service(FEED, [command, reply]))

    @device.on("connection")
    def on_connection(connection):
        event("CONNECTED")
        @connection.on("disconnection")
        def on_disconnection(*_):
            collar.disconnected(connection.handle)

async def serve(port: int, case: str, identity_version: int, *, timed_song: bool = False,
                simulate_timer: bool = False, tka_mode: str = "off", tka_checks: int = 1,
                tps_song: bool = False) -> None:
    from bumble.device import Device
    from bumble.hci import Address
    from bumble.transport import open_transport
    # Fixed virtual transport, loopback only. No option for USB, HCI socket or
    # physical adapter. The fixture never consumes a real owner's key/identity.
    if not 1024 <= port <= 65535:
        raise ValueError("Netsim port must be 1024..65535")
    transport = f"android-netsim:127.0.0.1:{port},name=tile-synthetic"
    event("NETSIM_CONNECTING", port=port, case=case, identity_version=identity_version,
          timed_song=timed_song, simulate_timer=simulate_timer)
    async with await open_transport(transport) as hci_transport:
        device = Device.with_hci(FIXTURE_NAME, Address(FIXTURE_ADDRESS if identity_version == 0 else PRIVATE_FIXTURE_ADDRESS), hci_transport.source, hci_transport.sink)
        collar = SyntheticCollar(case, timed_song=timed_song, simulate_timer=simulate_timer,
            tka_mode=tka_mode, tka_checks=tka_checks, tps_song=tps_song)
        install_gatt(device, collar)
        await device.power_on()
        await device.start_advertising(auto_restart=True, advertising_data=adv_data(identity_version), scan_response_data=scan_response_data(), advertising_interval_min=80, advertising_interval_max=100)
        event("ADVERTISING", display_name=FIXTURE_NAME, case=case, identity_version=identity_version,
              timed_song=timed_song, simulate_timer=simulate_timer)
        try:
            await hci_transport.source.terminated
        finally:
            collar.cancel_timer()

def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8877, help="loopback Netsim gRPC port")
    parser.add_argument("--case", choices=CASES, default="normal")
    parser.add_argument("--identity-version", type=int, choices=[0, 2], default=0)
    parser.add_argument("--timed-song", action="store_true", help="advertise READY timed-song bit and require exactly 15 seconds")
    parser.add_argument("--simulate-timer", action="store_true", help="simulate automatic song expiry; requires --timed-song")
    parser.add_argument("--tka-mode", choices=TKA_MODES, default="off", help="synthetic unsolicited heartbeat/fault or interleaving mode")
    parser.add_argument("--tka-checks", type=int, choices=(1, 2, 3), default=1, help="maximum scheduled checks at 5/10/15 seconds")
    parser.add_argument("--tps-song", action="store_true", help="advertise TPS and simulate official song-programming replies for synthetic bytes")
    args = parser.parse_args()
    if args.simulate_timer and not args.timed_song:
        parser.error("--simulate-timer requires --timed-song")
    # No HCI snoop logs or packet bytes; only synthetic event outcomes.
    logging.basicConfig(level=logging.WARNING, format="%(levelname)s %(name)s: %(message)s")
    asyncio.run(serve(args.port, args.case, args.identity_version, timed_song=args.timed_song,
                      simulate_timer=args.simulate_timer, tka_mode=args.tka_mode,
                      tka_checks=args.tka_checks, tps_song=args.tps_song))

if __name__ == "__main__":
    main()
