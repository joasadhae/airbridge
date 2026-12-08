# AirBridge Coordinated Icon Package

Editable SVG assets, platform launcher layers, monochrome Windows tray icons, and design tokens for **AirBridge** (Android + Windows local Wi-Fi companion).

## Folder Structure

- `brand/`
  - `airbridge-mark.svg` — Adaptive 24 × 24 mark (`currentColor` + `#0F766E` accent)
  - `airbridge-mark-light.svg` — Explicit light-surface variant (`#111827` + `#0F766E`)
  - `airbridge-mark-dark.svg` — Explicit dark-surface variant (`#F3F4F6` + `#2DD4BF`)
  - `airbridge-mark-mono.svg` — Single-color monochrome mark (`currentColor`)
- `android/`
  - `ic_launcher_background.svg` — 108 × 108 dp adaptive background layer
  - `ic_launcher_foreground.svg` — 108 × 108 dp adaptive foreground layer (centered within 66 × 66 dp safe zone)
  - `ic_store_512.svg` — 512 × 512 px composite store icon (`rx="112"`)
- `windows/`
  - `app-icon-256.svg` — 256 × 256 px Fluent desktop app tile
  - `tray-16.svg`, `tray-20.svg`, `tray-24.svg`, `tray-32.svg` — Grid-snapped monochrome system tray icons (`currentColor`)
  - `tray-16-offline.svg`, `tray-20-offline.svg`, `tray-24-offline.svg`, `tray-32-offline.svg` — Disconnected/unpaired tray state (`opacity="0.45"`)
- `ui-icons/` — 11 functional UI icons (`24 × 24 px` viewBox, `2 px` optical padding, `1.75 px` stroke):
  - `send.svg`, `receive.svg`, `file.svg`, `clipboard.svg`, `paired-device.svg`, `wifi-link.svg`, `ble-presence.svg`, `retry-reconnect.svg`, `verified.svg`, `warning.svg`, `transfer-failure.svg`
- `airbridge-sprite.svg` — Consolidated `<symbol>` SVG sprite sheet
- `icon-tokens.json` — Grid, safe-area, stroke, and Light/Dark color tokens
