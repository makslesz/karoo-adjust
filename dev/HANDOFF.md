# Karoo Adjust — Engineering Handoff & Research Notes

This document summarizes the exact state of **Karoo Adjust** (`dev.karooadjust`) as of **v0.2.1**, every hardware experiment already completed, all known SRAM AXS BLE protocol details, and the exact open questions required if a future session continues research toward active BLE MicroAdjust writes.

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

The original goal included triggering MicroAdjust steps (`+` / `−`) directly from the Karoo without touching the shifter buttons or phone app. Here is **everything already tested and proven** so future work does not repeat dead ends.

### 2.1 Already Ruled Out (Do Not Re-Test)
1. **`d905000a` is read-only (`props=[R]`)** and contains static `drivetrain_config` (`2x / 12-speed / 29 trim steps`), not live trim.
2. **Direct AES-128-EAX writes to `d905000b` (`props=[R,W,N]`) are rejected by firmware**:
   - Tested both minimal trim-only protobuf (`b0 01 <trim>`, 35 B sealed) and full `drivetrain_status` (`a0 01 <fd> a8 01 <rd> b0 01 <trim>`, 41 B sealed).
   - Tested both on a cold reconnect **and** 9 seconds after `SRAMBond v1` `FINALIZE 0x73` inside the exact same authenticated BLE connection.
   - In every case, Android's `ATT_PREPARE_WRITE_REQ` chunks succeeded (`ATT_RSP_PREPARE_WRITE`), and `ATT_EXECUTE_WRITE_REQ` failed with **`ATT status = 3 (GATT_WRITE_NOT_PERMITTED)`**.

### 2.2 Verified Official SRAM AXS App Wire Flow (iOS PacketLogger Captures)
Two complete iOS PacketLogger BLE HCI traces of the official SRAM AXS app connecting to a Force AXS RD (`FW 2.55.8`) and executing MicroAdjust (`12 → 11 → 12 → 13 → 12`) revealed the exact real write path:

1. **Connect & Discovery**:
   - Negotiates `MTU = 23` (20-byte ATT payload).
   - Reads plaintext `d9050004` (device list) and `d9050003` (usage record), enables notifications on `d9050003`, `adee0003-7726`, and `adee0003-7727`.
   - **Never reads or writes `d905000b`, `d905000a`, `d905ee52`, or `d905ee53`.**
2. **Session Authentication via `SRAMBond v2` (Service `d905ee58`)**:
   - Enables notifications on `d905ee59` (Challenge) and `d905ee5a` (KEX).
   - `TX ATT_WRITE_REQ d905ee5a` (16 B) → `RX Notify d905ee5a` (16 B).
   - `TX ATT_WRITE_REQ d905ee59` (12 B) → `RX Notify d905ee59` (12 B).
   - Disables notifications on `d905ee59` and `d905ee5a`.
3. **Node-Routed Encrypted Bus Tunnel (`adee0001-7726` / `adee0001-7727`)**:
   - Service `adee0001-7726-453c-a069-007ea97a0add`:
     - `adee0002-7726-453c-a069-007ea97a0add` (`[W, WNR]`): TX via `ATT_WRITE_CMD` (Write Without Response).
     - `adee0003-7726-453c-a069-007ea97a0add` (`[N]`): RX responses / status notifications.
   - Service `adee0001-7727-453c-a069-007ea97a0add`:
     - `adee0002-7727-453c-a069-007ea97a0add` (`[W, WNR]`): unused during MicroAdjust.
     - `adee0003-7727-453c-a069-007ea97a0add` (`[N]`): RX MicroAdjust replies.
   - **Transport framing (100% decoded)**:
     - Node IDs match `d9050002` / `d9050004`: `0xFC` = BLE App/Host, `0x81` = Rear Derailleur, `0x80` = Front Derailleur.
     - Single-packet message: `00 10 <src> <dst> <payload>` (up to 16 B payload).
     - Multi-packet message (`N` packets, `last = N - 1`):
       - Packet `0`: `00 (0x10 | last) <src> <dst> <first 16 B>`
       - Packet `k` (`1..last`): `(0x10 | k) <src> <up to 18 B>`
       - Verified up to 5-packet 72 B responses (`00 14 81 fc …`, `11 81 …`, `12 81 …`, `13 81 …`, `14 81 …`).
   - **Observed payload lengths after stripping transport headers**:
     - Keepalive / ping (`0xFC → 0x80` / `0x81`): **15 B**
     - Short status / ACK (`0x81 → 0xFC` on `adee0003-7726`): **16 B**
     - Config reads (`0xFC → 0x81`): **17 B** (replies 22–30 B)
     - **MicroAdjust step (`+1` or `−1`)**:
       - `TX adee0002-7726` (`0xFC → 0x81`): **26 B** (`00 11 fc 81 <16 B>` + `11 fc <10 B>`)
       - `RX adee0003-7727` (`0x81 → 0xFC`): **26 B** (`00 11 81 fc <16 B>` + `11 81 <10 B>`)
       - `RX adee0003-7726` (`0x81 → 0xFC`): **16 B** (`00 10 81 fc <16 B>`)
   - **Cipher clues**:
     - Lengths are arbitrary (15, 16, 17, 22, 25, 26, 27, 29, 30, 72 B) → stream/CTR/AEAD cipher, not block-aligned ECB/CBC.
     - Minimum payload is 15 B → overhead is strictly smaller than `SRAMBond v1`'s 32 B AES-EAX (`16 B nonce + 16 B tag`). Likely AES-CCM / AES-EAX with compact nonce + 4 B or 8 B MIC, or implicit counter derived from the `SRAMBond v2` session.
     - All payload bytes vary pseudorandomly across repeated identical actions (including repeated idle pings and repeated `−1` MicroAdjust taps).

### 2.3 Exact 3 Unknowns Needed to Unlock Writes
Passive BLE captures alone cannot derive these three pieces:
1. **`SRAMBond v2` (`d905ee58`) Math & KDF**: Exact algorithm for `d905ee5a` (16 B ↔ 16 B KEX — likely same `g=5, p=2^128-713` DH or random nonces), `d905ee59` (12 B ↔ 12 B challenge/response using `deviceKey`), and session key derivation.
2. **`adee0001` Encryption Layer**: Exact AEAD mode, nonce/counter construction, tag length, and whether `<src><dst>` or header bytes are passed as AAD.
3. **Inner MicroAdjust Command Schema**: Protobuf or binary RPC payload inside the 26 B `0xFC → 0x81` command (relative step vs absolute trim index).

*(Side curiosity not yet tested: `d905ee53` [SRAMBond v1 Token] decrypted to `proto=[f1=<uint32>]`, and `d90500c1` `[W,N]` is unmapped — however, because the official SRAM AXS app completely bypassed all `d905XXXX` write paths in favor of `SRAMBond v2` + `adee0001-7726`, the `adee0001` tunnel is almost certainly the real actuation path on modern AXS firmware.)*

---

## 3. Anonymized Force AXS RD (`Model 1103`, `FW 2.55.8`) GATT Map

Full 18-service summary verified via bonded GATT probe (all sensitive identifiers removed):

| Service | Characteristic | Props | Notes / Decrypted Shape |
|---|---|---|---|
| `0x1800` | `0x2a00`, `2a01`, `2a04`, `2aa6` | `[R,W]` / `[R]` | Standard GAP (`SRAM <serial>`) |
| `0x1801` | `0x2a05` | `[I]` | Service Changed |
| `0xfe51` | `d905fe54` | `[R]` | Serial (`u32le`) |
| `0xfe51` | `d905fe56` | `[R,W,WNR]` | Model ID (`u16le`, `1103` = Force AXS RD Max 36T) |
| `0xfe51` | `d905fe57` | `[R,W]` | 1 B (`0xaa`) |
| `0xfe51` | `d905fe58` | `[R]` | 40 B firmware record (`2.55.8`, git build ID) |
| `0x180f` | `0x2a19` | `[R,N]` | Battery Level (0–100%) |
| `d9050001` | `d9050002`, `0004`, `0003` | `[R]` / `[R,N]` | Paired bike component table (node IDs `0x81`, `0x80`, `0x48`, `0x49`) & usage record |
| `d905ee51` | `d905ee52` | `[W,WNR,N]` | **SRAMBond v1** Bond / DH KEX |
| `d905ee51` | `d905ee53` | `[R]` | **SRAMBond v1** Token (EAX decrypted 6 B: `proto=[f1=<u32>]`) |
| `d905fff0` | `d905fff1`, `d905fff2` | `[R,N]` | Identity protobuf |
| `d9050053` | `d9050054` | `[R,N]` | Encrypted live state alt (`proto=[f2=0, f3=1]`) |
| `d9050005` | `d9050006` | `[R,W,N]` | Encrypted shifting mode config (`proto=[f16=0, f17=1, f18=7, f19=1]`) |
| `d9050005` | **`d905000b`** | `[R,W,N]` | **Encrypted `drivetrain_status`**: `f20=fd_pos`, `f21=rd_pos`, **`f22=rd_trim`** (writes return `ATT 0x03`) |
| `d9050005` | **`d905000a`** | `[R]` | **Plaintext `drivetrain_config`**: `f23=fd_gears`, `f24=rd_gears`, **`f25=rd_num_trim`** |
| `d905001f` | `d9050028`, `0029` | `[R,W]` | Encrypted button/action configs (`f28` nested bytes) |
| `d9050023` | `d9050024`, `0025` | `[R,W]` | Encrypted timing/multishift configs (`f23=300, f24=200/300, f25=0`) |
| `d90500f0`/`00f5` | `d90500f1`–`00f9` | `[R,W]` | Encrypted 0-byte empty payloads (`32 B` EAX) |
| `d905ee58` | `d905ee59`, `ee5a`, `ee5b` | `[W,N]` / `[R]` | **SRAMBond v2** Challenge (`ee59`), KEX (`ee5a`), Create-Bond (`ee5b`) |
| `adee0001-7726` | `adee0002`, `adee0003` | `[W,WNR]` / `[N]` | **AXS Bus Tunnel (TX / Status RX)** — used for MicroAdjust |
| `adee0001-7727` | `adee0002`, `adee0003` | `[W,WNR]` / `[N]` | **AXS Bus Tunnel (Reply RX)** — returns MicroAdjust replies |
| `d90500c0` | `d90500c1` | `[W,N]` | Unmapped control channel |
| `d905000f` | `d9050012` | `[R,W]` | Encrypted config (`f28` nested bytes) |

---

## 4. Safety Guardrails & Pitfalls (Do Not Regress)

- **Hard DFU Write Denylist**: Never remove `AxsUuids.assertSafeToWrite()` blocking `0xFE59`, `8ec90003-f315-4f60-9fb8-838830daea50`, and `00001531-...`.
- **Never blindly write unmapped characteristics** (`d90500c1`, `d9050006`, `d9050024/25`, `d9050028/29`, `d9050012`, `d90500f1..f9`).
- **No pre-discovery `requestMtu()`**: Keep `discoverServices()` immediately after `onConnectionStateChange` (+250 ms settle).
- **Pairing-mode connect hygiene**: `runOfflineBond()` must always disconnect and connect fresh without calling `readSnapshot()` before `d905ee52` writes.
- **Karoo 3 UI & `RemoteViews` constraints**:
  - Screen is `480×800 px @ 300 dpi` (`256×426 dp`). Use compact button padding (`6–10 dp`) and `maxLines = 1`.
  - Keep `RemoteViews` bitmaps `< 100 KB` (draw only the dot bar as a `Bitmap`, keep text in native XML `TextView`s).
  - Pace `ViewEmitter.updateView()` to `>= 1000 ms` and do not emit `DataType.Field.SINGLE`.

---

## 5. Suggested Next Steps for a Future Session

### A. If Researching Active MicroAdjust Writes
1. Check for any public updates on `SRAMBond v2` (`d905ee58`) or `adee0001-7726` in community projects (`GaborWnuk/sram-axs`, `BikeBridge`) or official Hammerhead `karoo-ext` releases.
2. Once the `SRAMBond v2` KDF + `adee0001` cipher + MicroAdjust command schema are known:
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
