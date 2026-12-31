# Karoo Adjust — Engineering Handoff & Research Notes

This document summarizes the exact state of **Karoo Adjust** (`dev.karooadjust`) as of **v0.2.1**, every hardware experiment already completed, all known SRAM AXS BLE protocol details, open capture gaps, and the exact unknowns required if a future session continues research toward active BLE MicroAdjust writes.

---

## 1. Current Shipped State (`v0.2.1`)

**What is built, unit-tested, and verified on real Karoo 3 + SRAM Force AXS RD (`Model 1103`, FW `2.55.8`):**
- **BLE Discovery & Reliability (`AxsBleClient.kt`)**:
  - Scans by SRAM SIG Company ID `0x0933`, `SRAM ...` name, and vendor UUIDs; auto-highlights serials already paired on Karoo via `SavedDevices`.
  - Connects using cached `ScanResult.device` (preserves Nordic Random Static address type), pre-connect scan fallback, 250–350 ms settle delays, and 3× retry.
  - Skips `requestMtu(247)` before `discoverServices()` (Force AXS negotiates `MTU = 23` and takes ~2.3 s to reply, which causes Android 12 to drop `onServicesDiscovered()` if overlapped).
- **Offline Pairing (`SRAMBond v1` on `d905ee52`)**:
  - Connects cleanly **without** reading `d905000a` first (while in pairing mode, `d905000a` can time out and wedge Android's `BluetoothGatt.mDeviceBusy`).
  - Buffers the full 64-byte notification stream (`16 B devicePub || 48 B keyBlob`) before slicing so both split (`16+20+20+8`) and coalesced (`20+20+20+4`) MTU-20 deliveries succeed.
  - Persists `deviceKey` in AndroidX DataStore (`DeviceStore.kt`).
- **Live MicroAdjust Read & Auto-Refresh (`ProtobufCodec.kt`, `MicroAdjustController.kt`)**:
  - Reads static `d905000a` (`drivetrain_config`: `f23=fd_num_gears`, `f24=rd_num_gears`, `f25=rd_num_trim`) and decrypts live `d905000b` (`drivetrain_status`: `f20=fd_position`, `f21=rd_position`, **`f22=rd_trim`**).
  - Subscribes to `d905000b` CCCD notifications and re-reads/decrypts on every state-change ping (120 ms burst debounce), so shifter MicroAdjust clicks update live automatically.
  - Auto-disconnects after 90 s of inactivity (releasing Karoo Bluetooth arbitration) to preserve derailleur battery.
- **UI & Karoo Extension**:
  - Guided 3-step first-launch setup (`Permissions → Scan → Pair Once`) + ultra-clean live trim view (`TrimScale.kt`, `MainActivity.kt`) with 29/23-point dotted scale, center tick, directional offset badge, and tucked **⚙ Settings & Diagnostics** screen.
  - Adaptive Karoo ride data field (`ADJUST` in `MicroAdjustDataType.kt` + `TrimDotBitmapRenderer.kt`): full-page, wide strip, and compact tile layouts with Karoo-native aligned `12/29` typography, day/night aware Canvas dot bar (`< 100 KB` IPC safe), 1000 ms `ViewEmitter` pacing, `ActiveRidePage` auto-connect, and tap-to-refresh.
  - Two AXS Bonus Actions: `Open AXS Trim View` (`open-adjust-ui`) and `Refresh AXS Trim` (`refresh-trim`).
  - 12/12 JVM unit tests passing (`AesEaxTest`, `SramBondTest`, `ProtobufCodecTest`); R8-minified `app-release.apk` is ~1.6 MB with Karoo `dev/manifest.json` published to GitHub Releases.

---

## 2. Unsolved Goal: Active MicroAdjust Writes over BLE

The original goal included triggering MicroAdjust steps (`+` / `−`) directly from the Karoo without touching the shifter buttons or phone app. Note that **there is currently no non-BLE shortcut on Karoo**: Hammerhead's native SRAM AXS integration runs over one-way **ANT+** telemetry, and `karoo-ext` (`1.1.9`) exposes no derailleur actuation or MicroAdjust APIs.

### 2.1 Already Tested & Narrowed Down
1. **`d905000a` is read-only (`props=[R]`)** and contains static `drivetrain_config` (`2x / 12-speed / 29 trim steps`), not live trim.
2. **Direct AES-128-EAX writes to `d905000b` (`props=[R,W,N]`) return `ATT status = 3 (GATT_WRITE_NOT_PERMITTED)` under both unauthenticated and `SRAMBond v1` sessions**:
   - Tested both minimal trim-only protobuf (`b0 01 <trim>`, 35 B sealed) and full `drivetrain_status` (`a0 01 <fd> a8 01 <rd> b0 01 <trim>`, 41 B sealed).
   - Tested both on a cold reconnect **and** 9 seconds after `SRAMBond v1` `FINALIZE 0x73` inside the exact same authenticated BLE connection.
   - In every case, `MTU = 23` (same as the official app) required long writes: every `ATT_PREPARE_WRITE_REQ` chunk succeeded (`ATT_RSP_PREPARE_WRITE`), and `ATT_EXECUTE_WRITE_REQ` returned **`ATT status = 3 (GATT_WRITE_NOT_PERMITTED)`** — matching a Nordic SoftDevice write-authorization callback rejecting the commit, not a chunking bug.
   - **Precision caveat**: That definitively rules out unauthenticated and `SRAMBond v1`-only writes, and because the official app completely ignores `d905000b`, direct writes are very likely disabled on FW `2.55.8`. Strictly speaking, it has not yet disproven `d905000b` being gated on a `SRAMBond v2` session or a `d905ee53` token handshake.
3. **Observed `SRAMBond v1` ↔ `SRAMBond v2` key relationship**:
   - Running `SRAMBond v1` (`d905ee52`) on Karoo forced the iOS SRAM AXS app to prompt *"Reauthorize derailleur"* (requiring a physical AXS-button hold).
   - Completing that reauthorization in the iOS app then invalidated Karoo's `SRAMBond v1` `deviceKey` (`d905000b` failed AES-EAX decryption on the next Karoo connect).
   - This is strong evidence that **v1 and v2 share a single persistent per-device key slot** (or that re-pairing either path rotates/wipes the shared key). However, a **fresh pairing-mode capture** of the iOS app has **not** yet been recorded, so `d905ee5b` (`[R]`, reads `0xff` when idle) has not been observed during pairing mode, and it is unverified whether a normal iOS reconnect (without key mismatch) leaves `deviceKey` untouched.

### 2.2 Verified Official SRAM AXS App Reconnect & MicroAdjust Wire Flow
From two iOS PacketLogger BLE HCI traces of the official SRAM AXS app on a Force AXS RD (`FW 2.55.8`) — one mid-session capture of four MicroAdjust taps (`12 → 11 → 12 → 13 → 12`, 22 `adee` packets) and one full reconnect + one tap (`12 → 11`, 4 `ee58` + 43 `adee` packets):

1. **Reconnect Setup**:
   - Negotiates `MTU = 23` (20-byte ATT payload).
   - Enables notifications on `d9050003`, `adee0003-7726`, and `adee0003-7727`, and reads plaintext `d9050004` (device list) and `d9050003` (usage record). *(Unverified whether reading `0004`/`0003` or subscribing to `0003` before `d905ee58` is mandatory.)*
   - **Never reads or writes `d905000b`, `d905000a`, `d905ee52`, or `d905ee53`.**
2. **Session Authentication via `SRAMBond v2` (Service `d905ee58`)**:
   - Enables notifications on `d905ee59` (`[W,N]`, Challenge) and `d905ee5a` (`[W,N]`, KEX).
   - `TX ATT_WRITE_REQ d905ee5a` (16 B) → `RX Notify d905ee5a` (16 B).
   - `TX ATT_WRITE_REQ d905ee59` (12 B) → `RX Notify d905ee59` (12 B).
   - Disables notifications on `d905ee59` and `d905ee5a`.
   - *(Note: only **one** `ee58` reconnect handshake was captured, so cross-reconnect variation of the `ee5a` 16 B and `ee59` 12 B values has not yet been compared across two connects.)*
3. **Node-Routed Encrypted Bus Tunnel (`adee0001-7726` / `adee0001-7727`)**:
   - Service `adee0001-7726-453c-a069-007ea97a0add`:
     - `adee0002-7726` (`[W, WNR]`): TX via `ATT_WRITE_CMD` (Write Without Response).
     - `adee0003-7726` (`[N]`): RX startup query replies (22–72 B) and 16 B status/ACK notifications.
   - Service `adee0001-7727-453c-a069-007ea97a0add`:
     - `adee0002-7727` (`[W, WNR]`): unused in both captures.
     - `adee0003-7727` (`[N]`): RX 26 B MicroAdjust replies (asymmetric split with `adee0003-7726`'s 16 B ACK — reason not yet established).
   - **Observed transport framing** *(consistent across all 65 `adee` packets in both captures on one 2x12 bike topology `0xFC`/`0x81`/`0x80`, up to 5 packets)*:
     - Node IDs match `d9050002` / `d9050004`: `0xFC` = BLE App/Host, `0x81` = Rear Derailleur, `0x80` = Front Derailleur.
     - Single-packet message: `00 10 <src> <dst> <payload>` (up to 16 B payload).
     - Multi-packet message (`N` packets, `last = N - 1`):
       - Packet `0`: `00 (0x10 | last) <src> <dst> <first 16 B>`
       - Packet `k` (`1..last`): `(0x10 | k) <src> <up to 18 B>`
       - Observed up to 5-packet 72 B responses (`00 14 81 fc …`, `11 81 …`, `12 81 …`, `13 81 …`, `14 81 …`).
     - *(Caveat: leading `0x00` on packet 0 and the `0x1_` high nibble did not vary across all 65 packets in this single-bike sample, but before implementing `AdeaTunnel.kt`, verify whether either acts as a channel/version/sequence field on other topologies or message types.)*
   - **Observed encrypted payload lengths (after stripping transport headers)**:
     - Keepalive / ping (`0xFC → 0x80` / `0x81`): **15 B**
     - Short status / ACK (`0x81 → 0xFC` on `adee0003-7726`): **16 B**
     - Config reads (`0xFC → 0x81`): **17 B** (replies 22–30 B)
     - **MicroAdjust step (`+1` or `−1`)**:
       - `TX adee0002-7726` (`0xFC → 0x81`): **26 B** (`00 11 fc 81 <16 B>` + `11 fc <10 B>`)
       - `RX adee0003-7727` (`0x81 → 0xFC`): **26 B** (`00 11 81 fc <16 B>` + `11 81 <10 B>`)
       - `RX adee0003-7726` (`0x81 → 0xFC`): **16 B** (`00 10 81 fc <16 B>`)
   - **Cipher deductions**:
     - Lengths are arbitrary (15, 16, 17, 22, 25, 26, 27, 29, 30, 72 B) → stream/CTR/AEAD cipher, not block-aligned ECB/CBC.
     - Minimum payload is 15 B → overhead is strictly smaller than `SRAMBond v1`'s 32 B AES-EAX (`16 B nonce + 16 B tag`).
     - **Every payload byte (including byte 0) varies pseudorandomly** across repeated identical actions (including repeated idle `0xFC → 0x80` pings and repeated `−1` MicroAdjust taps). That rules out a plaintext incrementing counter/nonce prefix, leaving either:
       1. an **implicit per-direction counter/nonce** derived from the `SRAMBond v2` session (or fully encrypted/masked wire bytes), or
       2. a **short random nonce** (which leaves very little plaintext headroom inside a 15 B ping alongside a MIC/tag).

### 2.3 Exact Open Questions & Highest-Value Passive Captures
1. **Highest-value missing passive captures (safe, read-only)**:
   - **Fresh iOS pairing-mode trace** (hold AXS button while PacketLogger is recording) to see `d905ee5b` (`[R]`) vs `d905ee5a`/`ee59`/`ee52` during pairing, and a **second reconnect trace** to compare whether `ee5a` (16 B) and `ee59` (12 B) are ephemeral per connect.
   - **Read-only `d905ee53` check on Karoo**: read `d905ee53` (`SRAMBond v1 Token`, `f1=<u32>`) across two separate reconnects vs after a re-bond to see whether `f1` is static, per-connection, or per-bond.
2. **Exact 3 cryptographic/protocol unknowns (not derivable from passive ciphertext alone)**:
   - **`SRAMBond v2` (`d905ee58`) Math & KDF**: Exact algorithm for `d905ee5a` (16 B ↔ 16 B), `d905ee59` (12 B ↔ 12 B), and session key derivation from `deviceKey`.
   - **`adee0001` AEAD Layer**: Exact cipher mode, nonce/counter construction, tag length, and AAD (e.g. `<src><dst>`).
   - **Inner MicroAdjust Command Schema**: Protobuf or binary RPC payload inside the 26 B `0xFC → 0x81` command (relative step vs absolute trim index).

---

## 3. Anonymized Force AXS RD (`Model 1103`, `FW 2.55.8`) GATT Map

Full 18-service summary verified via bonded GATT probe (all personal serials, MACs, and keys removed):

| Service | Characteristic | Props | Notes / Decrypted Shape |
|---|---|---|---|
| `0x1800` | `0x2a00` | `[R,W]` | GAP Device Name (`SRAM <serial>`) |
| `0x1800` | `0x2a01`, `2a04`, `2aa6` | `[R]` | GAP Appearance, PPCP, Central Address Resolution |
| `0x1801` | `0x2a05` | `[I]` | Service Changed |
| `0xfe51` | `d905fe54` | `[R]` | Serial (`u32le`) |
| `0xfe51` | `d905fe56` | `[R,W,WNR]` | Model ID (`u16le`, `1103` = Force AXS RD Max 36T) |
| `0xfe51` | `d905fe57` | `[R,W]` | 1 B (`0xaa`) |
| `0xfe51` | `d905fe58` | `[R]` | 40 B firmware record (`2.55.8`, git build ID) |
| `0x180f` | `0x2a19` | `[R,N]` | Battery Level (0–100%) |
| `d9050001` | `d9050002`, `0004` | `[R]` | Paired bike component table (node IDs `0x81`, `0x80`, `0x48`, `0x49`) |
| `d9050001` | `d9050003` | `[R,N]` | Plaintext usage record |
| `d905ee51` | `d905ee52` | `[W,WNR,N]` | **SRAMBond v1** Bond / DH KEX |
| `d905ee51` | `d905ee53` | `[R]` | **SRAMBond v1** Token (EAX decrypted 6 B: `proto=[f1=<u32>]`, sampled once) |
| `d905fff0` | `d905fff1`, `d905fff2` | `[R,N]` | Identity protobuf |
| `d9050053` | `d9050054` | `[R,N]` | Encrypted live state alt (`proto=[f2=0, f3=1]`) |
| `d9050005` | `d9050006` | `[R,W,N]` | Encrypted shifting mode config (`proto=[f16=0, f17=1, f18=7, f19=1]`) |
| `d9050005` | **`d905000b`** | `[R,W,N]` | **Encrypted `drivetrain_status`**: `f20=fd_pos`, `f21=rd_pos`, **`f22=rd_trim`** (writes return `ATT 0x03` unauth/v1) |
| `d9050005` | **`d905000a`** | `[R]` | **Plaintext `drivetrain_config`**: `f23=fd_gears`, `f24=rd_gears`, **`f25=rd_num_trim`** |
| `d905001f` | `d9050028`, `0029` | `[R,W]` | Encrypted button/action configs (`f28` nested bytes) |
| `d9050023` | `d9050024`, `0025` | `[R,W]` | Encrypted timing/multishift configs (`f23=300, f24=200/300, f25=0`) |
| `d90500f0`/`00f5` | `d90500f1`–`00f9` | `[R,W]` | Encrypted 0-byte empty payloads (`32 B` EAX) |
| `d905ee58` | `d905ee59` | `[W,N]` | **SRAMBond v2** Challenge (12 B ↔ 12 B on reconnect) |
| `d905ee58` | `d905ee5a` | `[W,N]` | **SRAMBond v2** KEX (16 B ↔ 16 B on reconnect) |
| `d905ee58` | `d905ee5b` | `[R]` | **SRAMBond v2** Create-Bond (reads `0xff` when idle; uncaptured in pairing mode) |
| `adee0001-7726` | `adee0002-7726` | `[W,WNR]` | **AXS Bus Tunnel 7726 TX** (`ATT_WRITE_CMD`, used for queries & MicroAdjust) |
| `adee0001-7726` | `adee0003-7726` | `[N]` | **AXS Bus Tunnel 7726 RX** (startup replies & 16 B MicroAdjust ACKs) |
| `adee0001-7727` | `adee0002-7727` | `[W,WNR]` | **AXS Bus Tunnel 7727 TX** (unused in captures) |
| `adee0001-7727` | `adee0003-7727` | `[N]` | **AXS Bus Tunnel 7727 RX** (26 B MicroAdjust replies) |
| `d90500c0` | `d90500c1` | `[W,N]` | Unmapped control channel |
| `d905000f` | `d9050012` | `[R,W]` | Encrypted config (`f28` nested bytes) |

---

## 4. Safety Guardrails & Pitfalls (Do Not Regress)

- **Hard DFU Write Denylist**: Never remove `AxsUuids.assertSafeToWrite()` blocking `0xFE59`, `8ec90003-f315-4f60-9fb8-838830daea50`, and `00001531-1212-efde-1523-785feabcd123` (all three are also flagged `[DFU-FORBIDDEN]` in `dumpGattReport()`).
- **Never blindly write unmapped characteristics** (`d90500c1`, `d9050006`, `d9050024/25`, `d9050028/29`, `d9050012`, `d90500f1..f9`).
- **No pre-discovery `requestMtu()`**: Keep `discoverServices()` immediately after `onConnectionStateChange` (+250 ms settle).
- **Pairing-mode connect hygiene**: `runOfflineBond()` must always disconnect and connect fresh without calling `readSnapshot()` before `d905ee52` writes.
- **Future `AdeaTunnel` `WRITE_TYPE_NO_RESPONSE` pacing note**: `AxsBleClient.writeCharacteristicLocked(..., withResponse = false)` awaits `onCharacteristicWrite` per packet. That helps pace multi-packet `MTU = 23` chunks on Android 12, but when implementing `adee0002-7726` writes in the future, verify on Karoo 3 that consecutive `WRITE_TYPE_NO_RESPONSE` calls fire `onCharacteristicWrite` promptly and don't stall while replies arrive on `adee0003-7726`/`7727`.
- **Karoo 3 UI & `RemoteViews` constraints**:
  - Screen is `480×800 px @ 300 dpi` (`256×426 dp`). Use compact button padding (`6–10 dp`) and `maxLines = 1`.
  - Keep `RemoteViews` bitmaps `< 100 KB` (draw only the dot bar as a `Bitmap`, keep text in native XML `TextView`s).
  - Pace `ViewEmitter.updateView()` to `>= 1000 ms` and do not emit `DataType.Field.SINGLE`.

---

## 5. Suggested Next Steps for a Future Session

### A. If Researching Active MicroAdjust Writes
1. Capture a **fresh pairing-mode iOS trace** (`d905ee5b`) + a **second reconnect trace** (`ee5a`/`ee59` ephemerality) and run a read-only `d905ee53` check across reconnects vs re-bonds.
2. Check community research (`GaborWnuk/sram-axs`, `BikeBridge`) or future `karoo-ext` releases for `SRAMBond v2` (`d905ee58`) and `adee0001-7726` protocol specs.
3. Once the `SRAMBond v2` KDF + `adee0001` cipher + MicroAdjust command schema are known:
   - Implement `SramBondV2.kt` and `AdeaTunnel.kt` as pure-Kotlin, zero-dependency classes with full JVM known-answer unit tests before touching hardware.
   - Wire into `AxsBleClient.kt` + `MicroAdjustController.kt`, confirm motor movement + `d905000b` `f22` readback on hardware, then re-expose `+`/`−` controls in `InRideAdjustActivity`, `MicroAdjustDataType`, and `BonusAction`s.

### B. Standalone Improvements (No `SRAMBond v2` Required)
- **Hardware testing on other drivetrains**: Verify `1..23` on Eagle Transmission (`RD-GX-E-B1`, `XX SL`, etc.), Rival/Red AXS, and Karoo 2 (`320×480`).
- **Multi-bike switcher**: Allow saving & toggling between multiple paired AXS rear derailleurs in Settings.
- **Extension polish**: Add a release icon PNG + Karoo screenshots to GitHub Releases and `dev/manifest.json` (`iconUrl`, `screenshotUrls`) for `awesome-karoo` / Karoo Extensions browser submission.

---

## 6. Build, Test & Release Commands

```bash
# Run JVM unit tests + build debug & R8-minified release APKs
./gradlew testDebugUnitTest assembleDebug assembleRelease

# Install release APK on USB/wireless Karoo & capture screenshot
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell am start -n dev.karooadjust/.ui.MainActivity
adb exec-out screencap -p > karoo_screen.png

# Inspect live BLE logs on Karoo
adb logcat -d -s AxsBleClient:V MicroAdjustController:V AndroidRuntime:E | tail -n 60
```

When cutting a new release:
1. Bump `versionCode` & `versionName` in `app/build.gradle.kts` and `dev/manifest.json`.
2. Build `./gradlew testDebugUnitTest assembleRelease`.
3. Upload `app/build/outputs/apk/release/app-release.apk` and `dev/manifest.json` to the new GitHub Release tag so `releases/latest/download/...` URLs stay current.
