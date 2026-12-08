# AirBridge

A personal Android ↔ Windows companion for local file transfer and clipboard synchronization.

## Product principles

- Same-network operation only; no cloud accounts or hosted backend.
- Wi-Fi is the high-bandwidth data plane.
- Bluetooth LE is a simultaneous control plane for discovery, presence, and lightweight control messages.
- Devices are paired explicitly and trust each other using locally stored cryptographic identities.
- No file or clipboard content is persisted by a server.

## Initial implementation strategy

Build and validate the transport before investing in UI:

1. Android and Windows discover each other over mDNS on the same LAN.
2. Add BLE advertisement/scanning as a parallel discovery and presence channel.
3. Pair devices using the Windows one-time code and persist a random paired key.
4. Establish an authenticated encrypted TCP session over Wi-Fi.
5. Add consent-based, verified file transfer and explicit clipboard actions.

## Projects

- `apps/android`: Kotlin Android application, built with Gradle command-line tools.
- `apps/windows`: C#/.NET Windows companion, built with the .NET command-line tools.
- `packages/protocol`: transport-independent protocol definitions.
- `docs`: architecture decisions, protocol, and implementation plan.

## Important platform constraint

Android restricts background clipboard reads. AirBridge does not read the clipboard while another app is in front. With **Auto-send clipboard text** enabled, it checks for changed text when AirBridge returns to the foreground; otherwise the user can tap the explicit send action. Windows monitoring and Android receiving are opt-in.

## Build status

The Android and Windows clients discover each other over mDNS. Windows displays an 8-digit one-time pairing code; after pairing, both clients store a generated 256-bit key and exchange authenticated, encrypted messages. Text clipboard sync is implemented: Windows monitoring and Android receiving are opt-in; Android auto-send checks for changed text when AirBridge is foreground, with an explicit send action as a fallback. Text is limited to 64 KB. File transfer works in both directions for files up to 100 MB. Both clients support selecting multiple files for sequential, receiver-approved transfers; 32 KiB encrypted chunks are size- and SHA-256-verified before completion. The Windows tray menu can open, reset pairing, or quit AirBridge; clicking its icon opens the window, and closing the window hides it to the tray.

Transfer cancellation is supported from the Windows window and Android foreground notification; canceling closes the transfer connection and removes incomplete receive files. Resumable transfers are still in development. The current custom cryptographic handshake is a prototype and must be replaced with reviewed TLS 1.3 mutual authentication before production use.
