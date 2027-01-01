# Synthetic BLE integration harness (test-only)

This fixture uses Google's Bumble with Android Emulator's **virtual** Bluetooth medium (Netsim). It contains no real account information, tracker credentials or host-adapter integration. It simulates the native client's expected authenticated ACK and state transitions; it does **not** establish an actual Tile's inbound MIC format, audible ringing, or audible Stop. In-memory GATT tests exercise a real Bumble virtual link, not Android itself. The Android Emulator run and real phone/physical tracker run are further independent gates.

## Verified synthetic fixture

- Display: **Test Tracker** (fictional fixture only).
- Fixed synthetic identity `0011223344556677`, static random virtual address `C0:11:22:33:44:55`, public test key bytes 00..0f. Never use this as an owner's real credential.
- FEED service UUID **and** selectable version-0 or synthetic owner-derived version-2 FEED service data; v2 uses an unrelated virtual random address, never a real tracker. name in scan response so legacy advertising stays under 31 bytes. WRITE_WITHOUT_RESPONSE command and NOTIFY reply characteristics, including automatically managed CCCD.
- Client owner proof (synthetic key), signed command verification, simulation-only Ring/Stop and signed responses. Ring simulation state persists across Bluetooth disconnect/reconnect and changes only when Stop is applied, unless the optional synthetic timed-song expiry is enabled. Modes for missing Ring ACK, Stop rejection, corrupted Stop response MIC, and injected unexpected GATT loss after an acknowledged Ring.
- JSON outcome events; no raw packets or credentials. Test-only transport hardcoded to loopback Netsim, no USB or host HCI.
- Source reference: [python-tile-ble](https://github.com/joostlek/python-tile-ble) (MIT), [node-tile](https://github.com/lesleyxyz/node-tile) (MIT), [unmerged Stop research PR](https://github.com/joostlek/python-tile-ble/pull/36). Fixture implements independent test expectations and synthetic incoming MIC; no claim that the open PR was released or physical stop works on any given tracker.

## Reproduce local self-tests (no emulator, no physical radio)

```sh
uv venv --python 3.13 .venv
uv pip install --python .venv/bin/python --only-binary=:all: -r requirements.lock
PYTHONDONTWRITEBYTECODE=1 .venv/bin/python -m unittest -v
```

The tests run the simulated protocol plus real in-memory Bumble LocalLink virtual GATT end-to-end tests. These scan and verify FEED advertisements, connect, discover characteristics, subscribe, and exercise independent authenticated Ring/Stop on both retained and reconnected sessions. The strict timed fixture requires exactly the appended duration byte 15 (legacy requires that byte absent), rejects invalid shape/duration, and checks nonce progression. An unexpected peripheral-initiated GATT loss preserves synthetic ringing, accepts a new authorised Stop session only, and rejects a replayed Ring. A deterministic optional timer test checks the scheduled duration and stale callback cancellation. The pure synthetic suite passed 14/14 in the preview development environment. No audio or Android device is used.

## Android Emulator run

Use a dedicated x86_64 AVD on a test host with supported hardware acceleration and a recent Android Emulator. Never install fixtures on an owner's release phone. The API37.0 default x86_64 system image is sufficient for synthetic BLE. Set JAVA_HOME and ANDROID_HOME for your development environment before running the following commands.

```sh
: "${JAVA_HOME:?Set JAVA_HOME to JDK 21}"
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$PATH"
# Dedicated project-owned AVD directory and unique name; do not overwrite an existing AVD.
export ANDROID_AVD_HOME="$HOME/.android/tag-finder-test-avds"
mkdir -p "$ANDROID_AVD_HOME"
sdkmanager "system-images;android-37.0;default;x86_64"
printf 'no\n' | avdmanager create avd --name tiledogs-api37 --package "system-images;android-37.0;default;x86_64" --device pixel_9_pro_xl
emulator -avd tiledogs-api37 -port 5560 -accel on -cores 2 -memory 3072 \
  -no-window -no-audio -no-snapshot -no-boot-anim -gpu swiftshader \
  -packet-streamer-endpoint default -netsim-args "--grpc-port 8877"
```

- The custom port is for local Netsim gRPC. Ensure 8877 and 5560/5561 are free before launch. Inspect actual listeners using `ss -ltn`, confirm loopback only (127.0.0.1/::1), and stop the new emulator if any control or Netsim socket unexpectedly binds to a public interface. No Internet-exposed gRPC, adb, or control server. See [Google Bumble platform integration](https://google.github.io/bumble/platforms/android.html).
- Only after emulator boot is ready, in a separate process from this directory:
  ```sh
  .venv/bin/python sim_tile.py --port 8877 --case normal --identity-version 0
  ```
- Repeat with `--identity-version 2` to exercise the owner-derived private-identity known-answer fixture at an unrelated synthetic random address.
- Use **explicit** adb serial `emulator-5560` for all commands. Build/install debug and androidTest APK first, then run the Android worker's instrumentation fixture initialization/test. No user data/physical MAC is supplied to the fixture, and no debug injection is in release.
- Use actual Android UI to grant Nearby permission, discover the synthetic device, press Ring and judge positive response by recorded `OWNER_PROOF_ACCEPTED` + `RING_APPLIED` and native app acknowledgment. Press Stop and verify separate response + `STOP_APPLIED` with `ringing=false`. Record UI screenshots + synthetic logs. Negative cases use a *fresh* fixture process with `--case drop-ring-ack`, `corrupt-stop-mic` or `refuse-stop` and assert uncertain/error UI instead of fake success. Keep the synthetic identity out of all account/physical tracker screens.
- Check denied/revoked permissions, BT toggle, app restart and reboot, out of range (stop the synthetic process), then return. Don't claim a widget, background behavior, battery life or upgrade is verified unless explicitly tested.
- For **actual owner login and device inventory**, use ordinary authorized owner sign-in only, independently from synthetic fixture seed. If vendor acceptance is unavailable, record failure rather than substituting mock sign-in or Home Assistant. Use a clean debug app/AVD separate from fixture runs, do not capture login credential/OTP screens, redact private identities/tokens/MACs from diagnostic outputs. Emulator cannot give audible physical Ring/Stop evidence.
- Once done, use `adb -s emulator-5560 emu kill` and stop only the synthetic fixture process. Keep other host services untouched.


### Retained-song and 15-second gates (test-only)

Start a fresh virtual fixture for each gate. No host adapter or real grant is
used. The default synthetic identity can be changed to the private identity
with `--identity-version 2` in every case.

| Fixture arguments | What must be observed in the Android test |
|---|---|
| `--case normal` | Legacy READY has no timed bit; exactly one 4-byte synthetic Play, no duration byte. User Stop (or app deadline) uses the same authenticated GATT channel, with next nonce, before channel-close/disconnect. |
| `--case normal --timed-song` | READY payload index 9 flag 0x02. Exactly one 5-byte synthetic Play containing duration 15. Retained authenticated channel can accept explicit Stop. Timer simulation is **off**, so verify app-driven deadline with STOP_APPLIED; not just a synthetic self-expiry. |
| `--case disconnect-after-ring --timed-song` | Signed Ring ACK then fixture injects a real virtual peripheral disconnect after 750ms while still ringing. Expect INJECT_LINK_LOSS + DISCONNECTED(ringing=true), then fresh owner-authenticated STOP_APPLIED(ringing=false). Exactly 1 Ring attempt and 1 applied Ring; never RING_REPLAY_REJECTED or a second Ring. If LINK_LOSS_NOT_INJECTED occurs, the retained link had already been closed and the fault gate did not run. |
| `--case disconnect-after-ring` | Same fault and Stop-only reconnect on legacy without duration capability. |
| `--timed-song --simulate-timer` | Separate optional simulated hardware expiry; TIMER_EXPIRED at 15s if no Stop arrives first. Stop is still idempotent afterward. This is **not** proof of the application's own fallback timer, nor audible duration on real hardware. |
| `--timed-song --case drop-ring-ack` / `corrupt-stop-mic` / `refuse-stop` | Same negative authenticated-control assertions; no automatic Ring replay and no false Stop confirmation. |

The fault fixture rejects all further Play requests in that fixture process; a
fresh fixture must be started before a different intentional Ring. The
synthetic events include Ring attempt count, applied count and optional duration
without writing raw frames or secrets. The fixture takes account of the
documented production client expectation for a READY capability and MIC; it
does not independently establish every Tile's physical timed-song feature.

## Why no host radio passthrough?

Google documents an advanced, not universally supported HCI bridge approach for a **dedicated** physical USB controller. Do not detach, reconfigure or take ownership of a host controller used by another service. An app-level host BLE proxy would also not test the production Android GATT implementation. Physical Ring/Stop acceptance must use an authorised actual Android phone and owned tracker.

### Legacy avdmanager API37 workaround

Verified environment's legacy cmdline-tools 23.0 lists API37 package r06 but `avdmanager create avd` returns only `null`. Avoid downloading twice: obtain Google's exact system-image archive URL and checksum from [the official SDK repository metadata](https://dl.google.com/android/repository/sys-img/android/sys-img2-3.xml) for `system-images;android-37.0;default;x86_64`, extract the verified archive under `$ANDROID_HOME/system-images/android-37.0/default/` and retain its original source.properties. For SDK package registry, use the matching official package metadata (localPackage path and type-details, revision, display-name, uses-license, dependencies), not a downgraded API number. Current staged revision is r06; use official current revision for new install. Existing verified API37.0 platform from another local SDK may be copied/reflinked for avdmanager's target list; emulator does not need a new app compile SDK.

Rather than upgrading global SDK tools, create a new isolated AVD directory `$ANDROID_AVD_HOME/tiledogs-api37.avd` and descriptor `$ANDROID_AVD_HOME/tiledogs-api37.ini` (encoding UTF-8, absolute path to the new directory, target android-37.0). Use a dedicated test config.ini such as the following. Do not overwrite other AVDs.

```ini
AvdId=tiledogs-api37
avd.ini.displayname=Tag Finder API37
avd.ini.encoding=UTF-8
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=2
hw.ramSize=3072
hw.lcd.width=1080
hw.lcd.height=2400
hw.lcd.density=440
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader
hw.keyboard=yes
hw.touchScreen=yes
hw.audioInput=no
hw.audioOutput=no
hw.camera.back=none
hw.camera.front=none
disk.dataPartition.size=6G
skin.dynamic=yes
skin.name=1080x2400
skin.path=_no_skin
showDeviceFrame=no
image.sysdir.1=system-images/android-37.0/default/x86_64/
tag.id=default
tag.display=Default Android System Image
target=android-37.0
PlayStore.enabled=false
fastboot.forceColdBoot=yes
```

`emulator -list-avds` recognizes it. The launch flags above then boot Android17/SDK37 and start Netsim correctly. After stopping, reuse the same isolated AVD for the separately authorized app upgrade test using separately authorised test state. Never share an AVD image/snapshot or real enrolled owner data in a fixture.

### Authenticated unsolicited TKA gates (synthetic only)

The current normal-app diagnostic isolates a peer notification at roughly five
seconds after READY; this fixture models the documented TKA possibility, not a
claim about the actual physical tracker's notification. [Nordic's TOA compatibility
specification](https://docs.nordicsemi.com/r/bundle/sdk_nrf5_v16.0.0/page/group_t_o_a_c_o_m_p_a_t_i_b_i_l_i_t_y.html)
documents the advertised TKA capability and missing-ACK close reason.
[node-tile's TKA handler](https://github.com/lesleyxyz/node-tile/blob/main/src/services/AbstractTileService.ts)
sends a one-shot acknowledgement only when it receives a check.

Every TKA mode advertises ordinary Song and TKA READY payload index 2 bit 1.
Existing defaults remain unchanged. Use a fresh fixture process per case:

| Additional fixture options | Expected result |
|---|---|
| `--tka-mode valid` | At 5 seconds from READY, signed 0x0A/03 notification; verify exactly one signed client 0x08/03 with next send nonce, then no protocol ACK from TKA. Observe TKA_ACK_VERIFIED; later Ring/Stop ACKs remain independent. |
| `--tka-mode valid --tka-checks 3` | Bounded checks at 5/10/15 seconds only while same session remains valid. A second check is not sent if the previous still awaits ACK. |
| `--tka-mode bad-mic` | Corrupted MIC check; no ACK, no operation on invalidated session. |
| `--tka-mode unknown` | Valid MIC but unknown TKA subtype; no ACK, invalidate channel. |
| `--tka-mode close` | Authenticated CHANNEL_CLOSE/TKA missing; no TKA ACK or additional Ring on invalid session. |
| `--tka-mode interleaved --timed-song` | First actual operation has an injected signed TKA check before its operational ACK, which is released only after validated heartbeat response. Heartbeat itself is not a Ring/Stop acknowledgment. |

The local-only tests independently verify the directional nonce/MIC, no
unrequested or replayed ACK, fault invalidation, no synthetic Ring on the
faulted session, and actual virtual GATT scheduling/notification. No physical
Bluetooth adapter, owner identity, production app, network account or audio is
used. The default fixture is still limited to loopback Netsim when its
standalone server is launched. Never equate a synthetic TKA outcome with
verified physical tracker behavior.
