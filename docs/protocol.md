# AirBridge protocol draft (v0.1)

All messages are versioned and framed. Control messages use UTF-8 JSON for the first prototype; file bytes use a binary frame format. The current prototype authenticates with a 128-bit pairing secret and protects session messages with AES-GCM over Wi-Fi TCP.

## Prototype pairing and session

Windows displays an 8-digit code once, and Android stores it encrypted with an Android Keystore key. The peers exchange fresh 32-byte nonces and prove the code with domain-separated HMAC-SHA256 messages. On success, Windows sends a new random 256-bit paired key encrypted in the initial AES-GCM session; Windows protects it with DPAPI and Android stores it encrypted with Android Keystore. Later sessions authenticate with this paired key. Control records use a fresh 12-byte AES-GCM nonce and the `AirBridge/v1` associated-data label. The code is hidden after pairing; five failed code attempts rotate it. Windows tray **Reset pairing** rotates the key and disconnects the current peer.

This is a prototype secure channel. Replace it with reviewed TLS 1.3 mutual authentication and add replay protection before production use. The current file-transfer prototype adds per-transfer chunk sequence checks, a 100 MB size cap, a temporary destination file, and final size/SHA-256 verification. The current clipboard feature sends text only after user opt-in or an explicit Android action.

## Common envelope

```json
{
  "version": 1,
  "type": "hello",
  "messageId": "uuid",
  "senderDeviceId": "stable-local-id",
  "sentAt": "2026-12-02T00:00:00Z",
  "payload": {}
}
```

## Initial message types

- `hello`: protocol version and device capabilities.
- `ping` / `pong`: liveness.
- `clipboard.update`: text payload, content hash, origin device ID, and event ID.
- `transfer.offer`: transfer ID, file name, byte length, MIME type, and expected SHA-256 (if precomputed).
- `transfer.accept` / `transfer.reject`: receiver decision.
- `transfer.chunk`: binary frame with transfer ID, sequence number, and bytes.
- `transfer.complete`: final byte count and SHA-256.
- `transfer.cancel`: cancellation request.
- `device.status`: Wi-Fi/BLE connection state and capabilities.

## Binary file frame

Prototype header fields:

- magic: 4 bytes (`ABF1`)
- transfer ID: 16 bytes
- sequence: unsigned 32-bit integer
- payload length: unsigned 32-bit integer
- payload: payload length bytes

All integer fields use network byte order. Validate every length before allocating or writing.

## BLE advertisement

The BLE advertisement should contain only an app service UUID and a short rotating discovery identifier. Do not put names, file names, clipboard text, pairing tokens, or long-lived device identifiers in advertisements.
