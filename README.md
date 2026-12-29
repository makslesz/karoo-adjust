# Karoo Adjust

> In-ride **SRAM AXS rear derailleur MicroAdjust** extension for the **Hammerhead Karoo** cycling computer.

Adjusting SRAM AXS rear derailleur trim mid-ride normally means pulling out your phone, opening the SRAM AXS app, and waiting for it to connect — or fumbling for the tiny recessed AXS button on the back of your shifter while riding with gloves and guessing which trim step you're on.

**Karoo Adjust** brings rear derailleur MicroAdjust straight onto your Hammerhead Karoo using the official [`karoo-ext`](https://github.com/hammerheadnav/karoo-ext) SDK and direct Bluetooth Low Energy (BLE) communication.

---

## Why a Separate BLE Connection?

A SRAM AXS rear derailleur contains **three separate radios** (per SRAM FCC filing `C9O-RDMB2`):

| Radio | Link | Purpose |
|---|---|---|
| **AIREA** | Shifter ⇄ Derailleur | Proprietary encrypted 2.4 GHz shifting & physical shifter-button trim |
| **ANT+** | Derailleur → Karoo | **One-way** telemetry broadcast (gear, battery, shift count) — cannot send commands back |
| **BLE** | Derailleur ⇄ App | Two-way GATT interface for diagnostics, live state, and MicroAdjust |

Because Karoo's native SRAM AXS integration uses **ANT+**, the rear derailleur's **BLE radio stays free while you ride** (as long as the SRAM AXS phone app is not actively holding a BLE connection). Karoo runs Android with full BLE support, so Karoo Adjust connects directly to the rear derailleur over BLE on demand — and automatically disconnects after 60 seconds of inactivity to preserve derailleur battery life.

```mermaid
flowchart LR
    subgraph Karoo["Hammerhead Karoo (Android / karoo-ext)"]
        DF["Tappable Data Field\n[ - ]  15 / 29  [ + ]"]
        UI["Full-Screen Ride Adjuster\n(Gloved-finger buttons)"]
        BA["AXS Bonus Actions\nOutboard / Inboard / Open UI"]
        EXT["KarooAdjustExtension\nRequestBluetooth • SavedDevices\nSHIFTING_REAR_GEAR • InRideAlert"]
        BLE["AXS BLE Client\nSRAMBond DH + AES-128-EAX\nProtobuf Codec"]
    end

    RD["SRAM AXS Rear Derailleur"]

    DF --> EXT
    UI --> EXT
    BA --> EXT
    EXT <--> BLE
    BLE <-->|"BLE GATT (on demand)"| RD
    RD -->|"ANT+ (native Karoo telemetry)"| EXT
```

---

## Current Status & Roadmap

- **Phase 1 — Read, Bond & GATT Probe (Implemented & Tested)**
  - BLE discovery for SRAM AXS components (Company ID `0x0933` / `SRAM <serial>`) with automatic serial matching against Karoo's `SavedDevices`
  - Plaintext reads of serial (`d905fe54`), model ID (`d905fe56`), firmware (`d905fe58`), battery (`0x2A19`), usage record (`d9050003`), and live **MicroAdjust (`d905000a`: min / current / max)** — no pairing required
  - Pure-Kotlin **AES-128-EAX** and **SRAMBond v1** offline Diffie–Hellman pairing (`d905ee52`) + encrypted live drivetrain status decryption (`d905000b`), unit-tested against NIST SP 800-38B CMAC vectors, Bellare–Rogaway–Wagner EAX vectors, and real hardware captures
  - Built-in **read-only GATT Probe** that enumerates every service, characteristic, and `READ`/`WRITE`/`NOTIFY` flag on your derailleur (saving a full report to `gatt_probe.txt`)
  - All three Karoo in-ride control surfaces wired up:
    1. **Adaptive Tappable Ride Data Field (`AXS MicroAdjust`)** — `[ - ] 15/29 [ + ]` on wide/full-width tiles, compact tap-to-open tile on narrow slots, paced to Karoo's ~900 ms `ViewEmitter` refresh cadence
    2. **Full-Screen Gloved-Finger Adjuster (`InRideAdjustActivity`)** — oversized `- OUTBOARD` / `+ INBOARD` buttons, visual trim bar, and live rear gear from Karoo's native `SHIFTING_REAR_GEAR` stream
    3. **AXS Bonus Actions** — `MicroAdjust Outboard (-)`, `MicroAdjust Inboard (+)`, and `Open MicroAdjust Screen` mappable to SRAM RED AXS Bonus Buttons or Wireless Blips, with `InRideAlert` banner and `PlayBeepPattern` audio confirmation
- **Phase 2 — Active MicroAdjust Writes (Next)**
  - Active BLE writes are intentionally locked (`PROBE MODE`) in Phase 1 until the exact MicroAdjust write characteristic and payload format are verified on real Road/Gravel eTap AXS hardware via the on-device GATT probe (and optional HCI capture).
  - Hard safety guardrail: Nordic Secure DFU (`0xFE59` / `8ec90003-f315-4f60-9fb8-838830daea50`) is permanently denylisted in code and can never be written to.

---

## Project Structure

```text
app/src/main/kotlin/dev/karooadjust/
├── KarooAdjustApplication.kt           # App-wide service container
├── axs/
│   ├── AxsUuids.kt                     # Verified SRAM AXS UUIDs & DFU write denylist
│   ├── ByteUtils.kt                    # Hex, little-endian, and BigInteger wire helpers
│   ├── ProtobufCodec.kt                # Zero-dependency protobuf parser/encoder (d905000a / d905000b)
│   ├── AesEax.kt                       # Standard AES-128-EAX (CMAC + CTR) on JCE AES-ECB
│   ├── SramBond.kt                     # Offline DH key exchange & frame sealing/unsealing
│   ├── AxsBleClient.kt                 # Coroutine-serialized Android BLE GATT client & probe
│   └── MicroAdjustController.kt        # On-demand BLE lifecycle, 60s idle disconnect, Karoo alerts
├── storage/
│   └── DeviceStore.kt                  # DataStore persistence for paired derailleur & deviceKey
├── extension/
│   ├── KarooAdjustExtension.kt         # KarooExtension service, SavedDevices, BonusAction handlers
│   ├── MicroAdjustDataType.kt          # Adaptive RemoteViews tappable ride data field
│   └── MicroAdjustActionReceiver.kt    # BroadcastReceiver for data-field button taps
└── ui/
    ├── MainActivity.kt                 # Karoo-sized setup, scanner, GATT probe & SRAMBond pairing UI
    └── InRideAdjustActivity.kt         # Full-screen gloved-finger in-ride adjustment screen
```

---

## Requirements & Compatibility

- **Karoo 3** (Android 12 / API 31) and **Karoo 2** (Android 8.1 / API 27) — `minSdk = 26`, `targetSdk = 35`
- **SRAM AXS Rear Derailleur** (Road/Gravel eTap AXS, MTB Eagle AXS, or Eagle Transmission)
- Built with Kotlin 2.0, Jetpack Compose Material 3, AndroidX DataStore, and [`com.github.hammerheadnav:karoo-ext:1.1.9`](https://github.com/hammerheadnav/karoo-ext) (resolved via JitPack — no GitHub Packages token required)

---

## Building & Testing

```bash
./gradlew testDebugUnitTest assembleDebug
```

- Runs all JVM unit tests (`AesEaxTest`, `SramBondTest`, `ProtobufCodecTest`)
- Produces the installable APK at `app/build/outputs/apk/debug/app-debug.apk`

---

## Installing on Karoo 3

### Option A — Hammerhead Companion App (Wireless)
1. Transfer `app/build/outputs/apk/debug/app-debug.apk` to your phone.
2. Share the APK to the **Hammerhead Companion** app and tap **Install** on your Karoo 3.

### Option B — USB via `adb`
1. Enable Developer Options and USB Debugging on your Karoo, connect over USB-C, and run:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

---

## Running the Phase 1 GATT Probe

1. Open **AXS Adjust** on your Karoo and grant Bluetooth permissions.
2. Wake your rear derailleur (shift once or bounce the bike), tap **Scan for SRAM AXS**, and select your derailleur.
3. Confirm live **MicroAdjust** (`current / max`) appears on screen.
4. Tap **GATT Probe** to inspect all services and writable characteristics on-device. The full report is also saved to `/sdcard/Android/data/dev.karooadjust/files/gatt_probe.txt` and can be pulled over USB:
   ```bash
   adb pull /sdcard/Android/data/dev.karooadjust/files/gatt_probe.txt .
   ```
5. *(Optional)* Tap **Pair Offline (SRAMBond v1)**, hold the derailleur's physical AXS button until its LED blinks rapidly, and confirm live encrypted gear decoding on `d905000b`.

---

## Acknowledgments & Disclaimer

- Built on Hammerhead's open-source [`karoo-ext`](https://github.com/hammerheadnav/karoo-ext) SDK and inspired by community Karoo extensions cataloged in [`timklge/awesome-karoo`](https://github.com/timklge/awesome-karoo).
- SRAM AXS BLE protocol documentation and cryptographic test vectors build on [`GaborWnuk/sram-axs`](https://github.com/GaborWnuk/sram-axs).
- Not affiliated with, endorsed by, or connected to SRAM LLC or Hammerhead. "SRAM", "AXS", and "Hammerhead Karoo" are trademarks of SRAM LLC.
