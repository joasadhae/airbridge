# AirBridge protocol draft (v0.1)

All messages are versioned and framed. Control messages use UTF-8 JSON for the first prototype; file bytes use a binary frame format. The transport is an authenticated encrypted Wi-Fi TCP session.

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
