# Karoo Adjust — Developer Documentation

Technical overview, build instructions, diagnostics, and architecture for **Karoo Adjust** (`dev.karooadjust`).

- **Protocol findings** (verified `d905000a`/`d905000b`, `SRAMBond v1`, and `SRAMBond v2`/`adee0001` write findings): [`PROTOCOL.md`](PROTOCOL.md)
- **Engineering handoff** (status, ruled-out paths, exact open research questions, and next steps for future sessions): [`HANDOFF.md`](HANDOFF.md)

---

## Architecture

```mermaid
flowchart LR
    subgraph Karoo["Hammerhead Karoo (Android / karoo-ext 1.1.9)"]
        DF["Adaptive Ride Data Field\nFull-page • Wide • Compact\n(RemoteViews + Canvas dot bar)"]
        UI["Compose UI (256x426 dp)\nGuided Setup • Live Trim • Settings"]
        BA["AXS Bonus Actions\nOpen Trim View • Refresh Trim"]
        EXT["KarooAdjustExtension\nRequestBluetooth • SavedDevices\nActiveRidePage • InRideAlert"]
        BLE["AxsBleClient\nSRAMBond v1 DH + AES-128-EAX\nd905000b Notify Auto-Refresh"]
    end

    RD["SRAM AXS Rear Derailleur"]

    DF --> EXT
    UI --> BLE
    BA --> EXT
    EXT <--> BLE
    BLE <-->|"BLE GATT (on demand, 90s idle timeout)"| RD
    RD -->|"ANT+ (native Karoo telemetry)"| EXT
```

### Key Source Files

```text
app/src/main/kotlin/dev/karooadjust/
├── KarooAdjustApplication.kt            # Singleton controller & DataStore container
├── axs/
│   ├── AxsUuids.kt                      # Verified SRAM AXS UUIDs & hard Nordic DFU write denylist
│   ├── ByteUtils.kt                     # Hex, little-endian, and BigInteger helpers
│   ├── ProtobufCodec.kt                 # Zero-dependency protobuf parser/encoder (d905000a / d905000b)
│   ├── AesEax.kt                        # Pure-Kotlin AES-128-EAX (CMAC + CTR) over JCE AES-ECB
│   ├── SramBond.kt                      # Offline DH (g=5, p=2^128-713) key unwrap & EAX frame decrypt
│   ├── AxsBleClient.kt                  # Coroutine-serialized Android BLE GATT client & GATT probe
│   └── MicroAdjustController.kt         # On-demand BLE lifecycle, d905000b live notify loop, Karoo alerts
├── storage/
│   └── DeviceStore.kt                   # DataStore persistence for paired derailleur & deviceKey
├── extension/
│   ├── KarooAdjustExtension.kt          # KarooExtension service, SavedDevices matching, ActiveRidePage
│   ├── MicroAdjustDataType.kt           # Adaptive RemoteViews data field (1s paced, Day/Night aware)
│   ├── TrimDotBitmapRenderer.kt         # High-DPI Canvas dot-bar bitmap renderer (<100 KB IPC safe)
│   └── MicroAdjustActionReceiver.kt     # BroadcastReceiver for data-field tap-to-refresh
└── ui/
    ├── TrimScale.kt                     # Shared Compose dotted trim scale & hero readout
    ├── MainActivity.kt                  # Guided 3-step setup, clean live trim view, tucked Settings/Diagnostics
    └── InRideAdjustActivity.kt          # Full-screen in-ride monitor (Bonus Action entry point)
```

---

## Requirements & Toolchain

- **JDK 17**
- **Android SDK** (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`) — compatible with Karoo 3 (API 31) and Karoo 2 (API 27)
- **Karoo SDK**: `com.github.hammerheadnav:karoo-ext:1.1.9` resolved via JitPack (no GitHub Packages token required)

### Build & Unit Tests

```bash
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

- Runs JVM unit tests (`AesEaxTest`, `SramBondTest`, `ProtobufCodecTest`) covering FIPS-197/NIST CMAC vectors, Bellare–Rogaway–Wagner EAX vectors, real `SRAMBond v1` fixtures, DFU write denylist, and 29-step/23-step trim calculations.
- Outputs:
  - `app/build/outputs/apk/debug/app-debug.apk`
  - `app/build/outputs/apk/release/app-release.apk`

### Sideloading via `adb` (USB or Wireless)

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell am start -n dev.karooadjust/.ui.MainActivity
```

---

## Hidden Diagnostics & GATT Probe

To keep the rider UI clean, diagnostics are hidden under the **⚙ Settings** button in the top-right corner of the app (**Settings → Diagnostics**):

- **Run GATT Probe**: Read-only enumeration of every service, characteristic, property flag, and decrypted SRAMBond payload. Also saves a text copy to `/sdcard/Android/data/dev.karooadjust/files/gatt_probe.txt`:
  ```bash
  adb pull /sdcard/Android/data/dev.karooadjust/files/gatt_probe.txt .
  ```
- **BLE Log**: Live ring buffer of recent scan, connect, MTU, bond, and notification events.
- **Hard Safety Guardrail**: `AxsUuids.assertSafeToWrite()` permanently denylists Nordic Secure DFU (`0xFE59`, `8ec90003-f315-4f60-9fb8-838830daea50`, `00001531-...`).

---

## Karoo 3 Hardware & SDK Notes

- **Screen density**: Karoo 3 is `480×800 px @ 300 dpi` (`256×426 dp`). Always use compact horizontal button padding (`6–10 dp`) and `maxLines = 1` in Compose to avoid Material 3 default `24 dp` padding clipping text.
- **BLE MTU**: SRAM AXS derailleurs negotiate `MTU = 23` (20-byte ATT payload). Do **not** call `requestMtu(247)` before `discoverServices()` on Android 12 — Force AXS takes ~2.3 s to answer MTU, which can stall `discoverServices()`.
- **`SRAMBond v1` stream fragmentation**: The derailleur streams `devicePublicKey(16 B) || keyBlob(48 B)` (64 B total) over `d905ee52` notifications. Depending on timing, BLE may deliver it split (`16 + 20 + 20 + 8`) or coalesced (`20 + 20 + 20 + 4`), so `performCreateBond()` buffers the full 64-byte stream before slicing.
- **`ViewEmitter` throttle**: Karoo silently drops `RemoteViews` updates sent faster than ~900 ms apart; `MicroAdjustDataType` paces emissions to `1000 ms` and omits `DataType.Field.SINGLE` so Karoo never renders a duplicate numeric overlay.

---

## Acknowledgments

- Hammerhead's open-source [`karoo-ext`](https://github.com/hammerheadnav/karoo-ext) SDK and [`timklge/awesome-karoo`](https://github.com/timklge/awesome-karoo) community extensions.
- [`GaborWnuk/sram-axs`](https://github.com/GaborWnuk/sram-axs) for the open-source `SRAMBond v1` documentation and cryptographic test vectors.
