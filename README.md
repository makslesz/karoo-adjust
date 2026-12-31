# Karoo Adjust

Live **SRAM AXS rear derailleur MicroAdjust** monitor for the **Hammerhead Karoo** cycling computer.

When you fine-tune shifting mid-ride using your shifters (hold the AXS button + tap a shift paddle), you normally have no idea which trim step you're on without pulling out your phone. **Karoo Adjust** connects directly to your rear derailleur over Bluetooth and shows your exact MicroAdjust position (`1–29` on Road/Gravel AXS, `1–23` on Transmission) and a high-contrast dotted scale right on your Karoo ride screen — updating automatically as you trim.

---

## Features

- **Ride Data Field & Dedicated Ride Page** — Add **AXS MicroAdjust** as a small tile, a wide strip, or a dedicated full-page ride screen so you can check trim with a single swipe without exiting your ride.
- **Glanceable Dotted Scale** — Crisp discrete dots with center reference tick, directional offset (`-3 OUT` / `CENTER` / `+2 IN`), and highlighted active position.
- **Auto-Updates Live** — Listens to derailleur BLE notifications so every shifter MicroAdjust click updates automatically (plus one-tap **Refresh** whenever the derailleur wakes from sleep).
- **Battery Friendly & 100% Offline** — Connects on demand over BLE (leaving Karoo's native ANT+ shifting untouched), disconnects automatically after 90 s of inactivity, and needs no SRAM account or phone connection.
- **Universal AXS Support** — Works with SRAM Road/Gravel eTap AXS (`1–29`), MTB Eagle AXS, and Eagle Transmission (`1–23`) on Karoo 3 and Karoo 2.

---

## Install

Download the latest release APK from the **[Releases page](https://github.com/makslesz/karoo-adjust/releases/latest)**:

- **Direct APK download:** [`app-release.apk`](https://github.com/makslesz/karoo-adjust/releases/latest/download/app-release.apk)
- **Karoo Extensions manifest:** [`manifest.json`](https://github.com/makslesz/karoo-adjust/releases/latest/download/manifest.json)

### Option 1 — Hammerhead Companion App (Karoo 3, easiest)
1. Download [`app-release.apk`](https://github.com/makslesz/karoo-adjust/releases/latest/download/app-release.apk) on your phone.
2. Share or open the APK with the **Hammerhead Companion** app.
3. Confirm the install prompt on your Karoo.

### Option 2 — Karoo Extensions Sideload URL
1. On your phone or Karoo Extensions manager, add the release URL:
   `https://github.com/makslesz/karoo-adjust/releases/latest/download/manifest.json`
2. Tap **Install**.

---

## First-Time Setup (1 minute)

1. Make sure the **SRAM AXS** app on your phone is closed (the derailleur accepts one BLE connection at a time).
2. Open **AXS Adjust** on your Karoo and grant Bluetooth access.
3. Wake your bike (bounce it or tap a shifter), tap **Scan for AXS**, and select your rear derailleur.
4. Hold the physical **AXS button** on your rear derailleur until the green LED blinks, then tap **Pair Derailleur**.

> **Note:** Pairing Karoo Adjust mints a new BLE bond key on the derailleur, so if you later reauthorize the derailleur in the official SRAM AXS phone app, that re-pairing rotates the key back to your phone. Simply tap the **⚙** icon in the top-right corner of **AXS Adjust** and tap **Re-pair Derailleur** (takes 5 seconds).

---

## Add to Your Ride Screen (Tile or Dedicated Page)

You don't need to leave your ride recording to check MicroAdjust:

1. On your Karoo, open **Profiles** → choose your ride profile → **Data Pages**.
2. Either add a field to an existing page or tap **Add Page** and pick a **1-field full-page layout** for a dedicated MicroAdjust screen.
3. Choose **ADJUST** (under the **AXS MicroAdjust** extension).
4. During a ride, swipe to that page — it connects automatically and updates live as you trim with your shifters. Tap anywhere on the field to wake/refresh on demand.
5. *(Optional)* In Karoo's **AXS Bonus Actions**, you can also map **Open AXS Trim View** or **Refresh AXS Trim** to a bonus button.

---

## Developer Docs & Protocol Notes

Build instructions, architecture, `adb` sideloading, and our hardware-verified SRAM AXS BLE protocol notes (`SRAMBond v1`, `d905000a`/`d905000b`, and `SRAMBond v2`/`adee0001` write findings) live in [`dev/README.md`](dev/README.md).

---

*Not affiliated with, endorsed by, or connected to SRAM LLC or Hammerhead. "SRAM", "AXS", and "Hammerhead Karoo" are trademarks of SRAM LLC.*
