# AirBridge transport

AirBridge discovers peers on local Wi-Fi and uses TCP. BLE advertises presence. It does not carry file bytes or pairing credentials.

## Pairing

New Windows pairing starts closed. **Show QR code** opens a two-minute setup window and displays an in-memory random 256-bit token. **Use manual code** opens a separate two-minute window for an eight-digit code. Starting one method invalidates the other. Five wrong proofs close the active window. Existing paired devices can reconnect without opening setup.

The peers exchange 32-byte nonces and prove possession of their pairing secret with domain-separated HMAC-SHA256. On first pairing, Windows installs a new random 256-bit paired key and sends it through the authenticated AES-GCM session. Windows protects the paired key with DPAPI. Android encrypts it using Android Keystore. Both apps use the paired key for subsequent connections.

QR pairing is preferred. The manual code is weaker against an observer who records setup traffic and guesses the code offline, so use it only on trusted Wi-Fi. The current custom protocol has not been independently audited. It has no forward secrecy and will need a reviewed replacement before use in higher-risk environments.

## Transfer framing

Control records retain version 1 JSON envelopes over newline-delimited TCP. A secure record uses a 12-byte nonce, ciphertext, and a 16-byte AES-GCM tag, with `AirBridge/v1` as associated data.

A file offer includes the transfer ID, file name, byte count, SHA-256, and optional capabilities. The receiver can approve or decline. Each side limits file chunk sizes and the receiver validates sequence, byte count, and whole-file SHA-256 before acknowledging completion.

Peers that both advertise `compactChunks` use one Base64 layer for file data. A compact line begins with `!` and encodes the nonce, ciphertext, and tag. The plaintext contains a four-byte big-endian sequence number followed by the file bytes. The authenticated context is `AirBridge/chunk/v2:<transfer-id>`. Older versions continue using the JSON chunk format. The frame reader rejects frames above its size limit and discards lines cut short by a disconnect.

The receiver can retain one partial for up to ten minutes. Resuming an approved send requires matching transfer details and a verified prefix. Pause messages keep an established session active while the sender is paused.
