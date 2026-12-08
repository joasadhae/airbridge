# Implementation plan

## Milestone 0 — Transport proof of concept

- Confirm Android phone and Windows adapter support the required BLE roles.
- Android advertises/scans BLE; Windows advertises/scans BLE, or establish one fixed central/peripheral role if simultaneous roles are unreliable.
- Discover Windows over mDNS from Android and Android over mDNS from Windows.
- Establish a local TCP connection and exchange `hello`/`ping` messages.
- Keep BLE presence active while Wi-Fi TCP carries messages.

Acceptance: both devices show each other as nearby; when Wi-Fi is available they establish an authenticated session; BLE status remains visible independently.

## Milestone 1 — Pairing and trust

- Generate per-installation key pairs.
- QR pairing with short-lived one-time token.
- Store trusted public keys locally; support revocation.
- Reject unpaired devices.

## Milestone 2 — File transfer

- Android to Windows and Windows to Android, with multi-file selection queued sequentially.
- Streaming to temporary files, progress, cancellation, SHA-256 verification.
- One concurrent transfer; no resume requirement initially.

## Milestone 3 — Clipboard

- Windows clipboard listener.
- Android explicit capture/share action to Windows.
- Echo-loop prevention and opt-in setting.

## Milestone 4 — Native polish

- Windows tray app and startup option.
- Android foreground service only when needed and with a clear persistent notification.
- Reconnection, settings, transfer notifications, and battery-aware BLE scanning.

## Milestone 5 — Hardening

- Test Wi-Fi changes, sleep/wake, adapter disable/enable, large files, duplicate names, cancellation, and corrupted frames.
- Add resumable transfers only after baseline reliability is measured.
