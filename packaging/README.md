# AirBridge releases

## Windows

Install Inno Setup 6 and the .NET 8 SDK. From the repository root, run:

```powershell
pwsh -File packaging/build-windows.ps1
```

The per-user x64 installer appears in `artifacts/windows`. Quit the running AirBridge instance from the tray before installing or upgrading. Setup includes the .NET desktop runtime and registers the Start menu shortcut, sign-in startup, and Explorer **Send to AirBridge**. Pairing and history remain in your user data folder across upgrades and uninstall.

## Android

Use the same release keystore for all updates to the release app. Set these environment variables in the build shell using your local keystore and secret manager:

- `AIRBRIDGE_KEYSTORE` with the absolute path to the keystore
- `AIRBRIDGE_STORE_PASSWORD`
- `AIRBRIDGE_KEY_ALIAS`
- `AIRBRIDGE_KEY_PASSWORD`

Run `gradlew.bat :app:assembleRelease` from `apps/android`. The APK is under `app/build/outputs/apk/release`. Without signing credentials the task produces an unsigned APK for build validation.

The debug and release APKs use the same app ID. Android requires matching signing certificates for an in-place upgrade. If the chosen release key differs from the installed debug key, installing the release requires a migration or uninstalling and pairing again.

### Windows Authenticode signing

Install the Windows SDK signing tools and make your trusted code-signing certificate available with its private key in the current user's Personal certificate store. Pass its thumbprint, with no key or password on the command line:

```powershell
pwsh -File packaging/build-windows.ps1 -SigningThumbprint YOUR_CERTIFICATE_THUMBPRINT
```

The build signs and timestamps the app executable and the installer with SHA-256, then verifies both through SignTool. Use `-SignTool` or `-TimestampUrl` if your provider specifies different tools or a different timestamp server. A build without a thumbprint is unsigned.
