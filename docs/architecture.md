# Architecture

## Scope

AirBridge connects one Android phone and one Windows PC on the same local network. It has no hosted backend, account system, cloud storage, or internet relay.

## Two concurrent planes

### Wi-Fi data plane

- Discovery: mDNS/DNS-SD service announcement, e.g. `_airbridge._tcp.local.`
- Session: TCP connection to the advertised endpoint.
- Security: TLS 1.3 with mutual device authentication using pinned device public keys (implementation spike must validate platform support and certificate provisioning).
- Payloads: framed control messages and streamed file chunks.
- Clipboard: small messages over the authenticated TCP session.

### Bluetooth LE control plane

- BLE advertising/scanning provides a second way to notice nearby paired devices and report presence.
- BLE is not used to carry normal files or clipboard payloads while Wi-Fi is healthy.
- A stable, app-specific service UUID identifies AirBridge advertisements.
- BLE identity hints must not be treated as authentication. Pairing and authorization happen using the QR/manual trust flow and authenticated Wi-Fi session.
- BLE can carry small presence/control messages when Wi-Fi drops, subject to OS background and adapter limitations.

## Discovery and pairing

1. Each installation generates a long-lived public/private key pair.
2. On first pairing, one device displays a QR code containing a short-lived pairing token, device public-key fingerprint, and local endpoint/discovery metadata.
3. The other device scans the QR code and the user confirms the fingerprint.
4. Both devices store the other's public key as trusted.
5. Subsequent connections authenticate against the stored identity. BLE advertisements alone never grant trust.

A manual six-digit comparison/pairing flow is the fallback if camera/QR support is not available.

## Connection state machine

`UNPAIRED -> DISCOVERING -> PAIRED -> CONNECTING_WIFI -> CONNECTED_WIFI_BLE`

Degraded states:
- `CONNECTED_WIFI_ONLY`: Wi-Fi works, BLE unavailable.
- `CONNECTED_BLE_ONLY`: BLE presence/control works, Wi-Fi unavailable; file transfer unavailable.
- `DISCONNECTED`: neither path is available.

Reconnect with bounded exponential backoff and jitter. Do not continuously scan at high duty cycle in the background.

## File transfer

- Stream to a temporary file; never load the entire file into memory.
- Initial chunk target: 256 KiB, tune by benchmark.
- Apply backpressure and limit concurrent transfers to one in MVP.
- Compute SHA-256 while streaming and verify before atomic rename.
- Support cancellation and cleanup in MVP; resumable transfer is a later milestone.
- Require confirmation for unknown devices. Auto-accept is configurable only for trusted paired devices.

## Clipboard

- Windows can monitor clipboard updates through native Windows APIs.
- Android background clipboard reads are restricted by the OS. MVP Android-to-Windows capture uses explicit app/notification/share actions.
- Use origin device ID, event ID, timestamp, and content hash to prevent echo loops and duplicate updates.
- Clipboard sync is opt-in and should avoid copying content marked sensitive where detectable.

## Security

- Pairing is explicit; revoke trusted devices at any time.
- Encrypt Wi-Fi sessions and authenticate both peers.
- BLE advertisement data is a discovery hint, not a secret or credential.
- Never transmit private keys.
- No cloud persistence of files or clipboard data.
