# SRAM AXS BLE Protocol Findings

Hardware-verified protocol notes from testing **Karoo Adjust** against a real **SRAM Force AXS RD Max 36T** (`Model ID 1103`, firmware `2.55.8`, build `g99fff42034.dir`, 2x12 road setup) on a Hammerhead Karoo 3 (Android 12) and comparing against iOS PacketLogger HCI captures of the official SRAM AXS app.

---

## 1. Three-Radio Architecture

Per SRAM FCC filing `C9O-RDMB2`, an AXS rear derailleur carries three radios:

| Radio | Link | Role |
|---|---|---|
| **AIREA** | Shifter ⇄ RD | Proprietary encrypted 2.4 GHz shifting & physical shifter MicroAdjust |
| **ANT+** | RD → Karoo | One-way telemetry broadcast (gear, battery, shift count) |
| **BLE** | RD ⇄ App / Karoo Adjust | Two-way GATT telemetry, diagnostics, and configuration |

Because Karoo's built-in AXS integration uses ANT+, the derailleur's BLE peripheral slot remains available during rides whenever the SRAM AXS phone app is closed.

---

## 2. Live MicroAdjust Reading (`d905000a` vs. `d905000b`)

Testing shifter MicroAdjust clicks directly against decrypted GATT dumps revealed an important correction to earlier public notes:

### `d905000a` — Static `drivetrain_config` (`props=[R]`, plaintext, 9 B)
Example raw bytes on 2x12 Force AXS: `b8 01 02 c0 01 0c c8 01 1d`

| Protobuf Field | Observed Value | Meaning |
|---|---|---|
| `f23` | `2` | `fd_num_gears` (front chainrings: 1 for 1x, 2 for 2x) |
| `f24` | `12` | `rd_num_gears` (cassette speeds — **not** current trim) |
| `f25` | `29` | `rd_num_trim` (total MicroAdjust positions: `1..29` on Road AXS, `1..23` on Eagle Transmission) |

### `d905000b` — Live `drivetrain_status` (`props=[R,W,N]`, AES-128-EAX encrypted, 41 B)
Frame format: `nonce(16 B) || ciphertext(9 B) || tag(16 B)` with empty EAX header under per-device `deviceKey`.
Example decrypted plaintext: `a0 01 01 a8 01 04 b0 01 0c`

| Protobuf Field | Observed Value | Meaning |
|---|---|---|
| `f20` | `1` | `fd_position` (live front chainring) |
| `f21` | `4` | `rd_position` (live rear gear) |
| **`f22`** | **`12`** | **`rd_trim` (actual live MicroAdjust position, `1..rd_num_trim`)** |

Subscribing to `d905000b` CCCD (`0x01 0x00`) delivers a state-change notification whenever the rider shifts or clicks MicroAdjust on the shifters; re-reading and decrypting `d905000b` tracks trim live.

---

## 3. Offline `SRAMBond v1` (`d905ee51` / `d905ee52`)

- Finite-field Diffie–Hellman with `g = 5`, `p = 2^128 - 713` (`0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFD37`), big-endian 16-byte wire encoding.
- While the RD is in pairing mode (AXS button held until LED blinks):
  1. Enable notifications on `d905ee52`.
  2. Write `INIT` (`00 01 02 … 0e 0f`) to `d905ee52`.
  3. Write `clientPub = 5^priv mod p` (16 B) to `d905ee52`.
  4. Buffer 64 bytes of notifications (`devicePub(16 B) || keyBlob(48 B)` — may arrive split or coalesced across 20-byte MTU frames).
  5. Compute `shared = devicePub^priv mod p` and `deviceKey = AES-128-EAX-decrypt(shared, keyBlob)`.
  6. Write `FINALIZE` (`0x73`) to `d905ee52`.
- Once stored locally, `deviceKey` decrypts `d905000b` across reconnects without re-pairing (until another client re-bonds and rotates `deviceKey`).
- Note: While the RD is in pairing mode, avoid issuing `d905000a` reads before `d905ee52` writes — stalled reads leave Android's `BluetoothGatt` busy.

---

## 4. Why Active MicroAdjust Writes Are Not Enabled Yet

Two hardware experiments proved how active MicroAdjust writes work on Force AXS firmware `2.55.8`:

1. **Direct writes to `d905000b` are rejected under unauthenticated and `SRAMBond v1` sessions:**
   Even immediately inside the same freshly-bonded `SRAMBond v1` connection (9 seconds after `FINALIZE 0x73`), both trim-only (`f22`, 35 B) and full `drivetrain_status` (`f20/f21/f22`, 41 B) AES-128-EAX writes have their `ATT_PREPARE_WRITE` chunks accepted, then fail at `ATT_EXECUTE_WRITE` with **`ATT status = 3 (GATT_WRITE_NOT_PERMITTED)`** (matching a Nordic SoftDevice write-authorization callback rejecting the commit, not a chunking/MTU bug). Because the official app ignores `d905000b`, direct writes are likely disabled on FW `2.55.8`, though gating on a `SRAMBond v2` session or `d905ee53` token handshake has not been strictly disproven.
2. **Official SRAM AXS app uses `SRAMBond v2` + the `adee0001` bus tunnel:**
   PacketLogger HCI traces of the official iOS SRAM AXS app reconnecting and stepping MicroAdjust (`12 → 11 → 12 → 13 → 12`) revealed:
   - The app never reads or writes `d905000b` or `d905000a`.
   - On reconnect, it authenticates using **`SRAMBond v2`** (`d905ee58`):
     - `d905ee5a` `[W,N]` (KEX): 16 B client ↔ 16 B derailleur
     - `d905ee59` `[W,N]` (Challenge): 12 B client ↔ 12 B derailleur
     - (`d905ee5b` `[R]` was not touched during reconnect; a fresh pairing-mode capture has not yet been taken.)
   - Mutual key invalidation observed: running `SRAMBond v1` (`d905ee52`) on Karoo forced the iOS SRAM AXS app to prompt for physical AXS-button reauthorization, and completing that reauthorization invalidated Karoo's `SRAMBond v1` `deviceKey` (causing `d905000b` AES-EAX tag mismatch). This is strong evidence that v1 and v2 share a single persistent key slot.
   - All subsequent queries and MicroAdjust commands travel over SRAM's second vendor bus family:
     - `adee0001-7726-453c-a069-007ea97a0add`: `adee0002` (`[W, WNR]` TX) and `adee0003` (`[N]` RX status/ACKs & startup replies)
     - `adee0001-7727-453c-a069-007ea97a0add`: `adee0002` (`[W, WNR]`, unused in captures) and `adee0003` (`[N]` RX MicroAdjust replies)
   - Observed transport framing (consistent across all 65 packets in two captures on one 2x12 bike topology `0xFC`/`0x81`/`0x80`, up to 5 packets):
     - Single packet: `00 10 <src> <dst> <encrypted_payload>`
     - Multi-packet (`last = N - 1`): packet 0 is `00 (0x10 | last) <src> <dst> <16 B>`, packet `k` (`1..last`) is `(0x10 | k) <src> <up to 18 B>`.
     - Note: whether leading `0x00` and the `0x1_` high nibble are fixed constants or channel/version fields has not yet been tested across other topologies.
   - Each MicroAdjust step sends a 26-byte encrypted payload (`0xFC → 0x81`) to `adee0002-7726`, receiving a 26-byte encrypted reply on `adee0003-7727` and a 16-byte status/ACK notification on `adee0003-7726`.

Because the `SRAMBond v2` session KDF, `adee0001` compact AEAD cipher, and inner command payloads are proprietary and undocumented, **Karoo Adjust** intentionally operates as a safe, zero-risk **live MicroAdjust monitor** until an official API or public specification for `SRAMBond v2` + `adee0001` becomes available.
