# AirBridge interface and icon design brief

Paste the prompt below into your design agent. Have it produce a polished, implementation-ready interface and icon package for both AirBridge apps. Keep the result consistent with the current product and separate existing behavior from future recommendations.

---

You are the product designer for **AirBridge**, a personal Android ↔ Windows companion. Design a connected interface system for both apps and a complete, cohesive icon family. Deliver concrete mockups/specifications and editable icon assets; do not write application code.

## Product and behavior

- AirBridge connects one Android phone and one Windows PC over the same local Wi-Fi network. It has no cloud account or hosted backend.
- Windows shows an 8-digit one-time pairing code. After pairing, both devices retain a private paired key. The Windows tray menu includes **Open**, **Reset pairing**, and **Quit AirBridge**; clicking the tray icon opens the window, and closing the window hides it to the tray.
- Connection uses Wi-Fi TCP. BLE is a separate nearby/presence signal and may be unavailable on some computers. Show Wi-Fi connection and BLE presence as separate states.
- Text clipboard sync is opt-in on Windows and Android. Android can auto-send changed clipboard text when AirBridge returns to the foreground, or use the explicit send action; it cannot read clipboard contents while another app is in front. Receiving on Android is separately opt-in. Keep source device and last-sync feedback visible.
- File sending is bidirectional. The sender chooses a file; the receiver must approve it and choose a destination. Transfers are limited to 100 MB and verify size and SHA-256 before completion. Show clear progress, success, rejection, disconnection, verification failure, and retry states. Cancellation and resumable transfers are future design recommendations unless explicitly marked as planned.
- Transfers and clipboard content stay on the local network. Never show cloud upload language.
- This is a proof of concept. Avoid claiming production security or inventing features the apps do not have.

## Design Android and Windows

1. **Android:** native Android / Jetpack Compose patterns, accessible touch controls, adaptive layout for phone screens.
2. **Windows:** a compact native-feeling desktop companion with the existing tray-first behavior. Include a window layout that remains useful at small sizes and keyboard/focus behavior for dialogs.

Keep the two apps recognizably related, but use platform-appropriate conventions rather than forcing identical layouts.

## Screens and states

- First launch, pairing-code entry, pairing success, paired-device details, reset/unpair confirmation.
- Main connection view: paired peer, Wi-Fi connected/disconnected/reconnecting, BLE nearby/not detected/unavailable, last contact, and a clear connected state.
- Clipboard settings and actions: Windows opt-in switch, Android receive switch, explicit Android send button, last-sync/source feedback, disabled/offline states, and a short privacy explanation.
- File transfer: choose a file, outgoing offer/progress, incoming approval, choose destination, progress, completion, reject, timeout, network loss, and integrity-check failure. Provide clear status copy and sensible next actions.
- Windows tray interactions: single-click/double-click to open, context menu with Open / Reset pairing / Quit AirBridge, startup behavior, and hidden-to-tray behavior when the window closes.
- Empty, unpaired, offline, permission denied, background service stopped, and BLE unavailable states.

## Icon package

Create a distinct AirBridge symbol and a consistent set of UI icons for:

- Android launcher icon (adaptive foreground and background, plus a 512 × 512 store/export version).
- Windows tray icon with legible 16, 20, 24, and 32 px variants, plus a 256 px app icon.
- Send, receive, file, clipboard, paired device, Wi-Fi link, BLE presence, retry/reconnect, verified, warning, and transfer failure.
- Light and dark surfaces, active/inactive states, and monochrome/single-color tray use.

Use a simple, recognizable silhouette that still reads at 16 px. Avoid tiny detail, letters, generic cloud imagery, and visual dependence on color alone. Supply editable SVG sources for vector icons and any platform export requirements; include a short note about padding, stroke weight, and color tokens. The app symbol should feel like a private local bridge between a phone and PC, without resembling a networking brand or security product too closely.

## Deliverables

1. A concise visual direction, palette, type guidance, spacing/radius tokens, and light/dark rules.
2. Key user flows and annotated low-fidelity wireframes, then high-fidelity mockups for both platforms.
3. Exact labels/status copy for the states above, plus component/state inventories.
4. The editable icon assets and an asset sheet showing sizes and states.
5. Accessibility notes: contrast, screen-reader names, touch target sizes, scalable text, Windows keyboard navigation, and focus behavior.
6. A short implementation handoff identifying which visuals are current behavior and which are recommendations for later.

Use realistic, concise copy. Make trust, connectivity, consent, and transfer progress easy to understand at a glance.
