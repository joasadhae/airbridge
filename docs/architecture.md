# Architecture

## Scope

AirBridge connects one Android phone and one Windows PC on the same local network. It has no hosted backend, account system, cloud storage, or internet relay.

## Two concurrent planes

### Wi-Fi data plane

- Discovery: mDNS/DNS-SD service announcement, e.g. `_airbridge._tcp.local.`
- Session: TCP connection to the advertised endpoint.
- Security: explicit 8-digit pairing code for the one-time handshake, followed by a generated 256-bit paired key. HMAC-SHA256 authenticates the handshake and AES-GCM protects session messages. The paired key is DPAPI-protected on Windows and encrypted with an Android Keystore key on Android. Replace the prototype PSK handshake with reviewed TLS 1.3 mutual authentication before production use.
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
- Current prototype chunk size: 32 KiB. Benchmark before increasing because encrypted JSON frames use nested Base64 encoding and have a 64 KiB line limit.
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
