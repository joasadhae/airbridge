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
3. Pair devices using a QR code containing a one-time pairing secret and Wi-Fi endpoint information.
4. Establish an authenticated encrypted TCP session over Wi-Fi.
5. Add bidirectional file transfer with streaming, checksums, cancellation, and progress.
6. Add clipboard synchronization with loop prevention and explicit Android capture actions.

## Projects

- `apps/android`: Kotlin Android application, built with Gradle command-line tools.
- `apps/windows`: C#/.NET Windows companion, built with the .NET command-line tools.
- `packages/protocol`: transport-independent protocol definitions.
- `docs`: architecture decisions, protocol, and implementation plan.

## Important platform constraint

Android restricts background clipboard reads. AirBridge will not promise silent background clipboard capture on stock Android. The initial UX will use explicit capture/share actions on Android and automatic monitoring on Windows. An optional keyboard/IME can be evaluated later.

## Build status

This repository is the initial implementation specification and project scaffold. The native clients and transport proof-of-concept are the next implementation step; this scaffold is not yet a runnable application.
