# AirBridge

Send files and clipboard text between a Windows PC and an Android phone over your local Wi-Fi. AirBridge requires no account or hosted server.

## Download AirBridge 0.2.3

AirBridge 0.2.3 is a prerelease. Download both apps from the same [GitHub release](https://github.com/joasadhae/airbridge/releases/tag/v0.2.3).

| Device | Download | Requirements |
| --- | --- | --- |
| Windows | [Windows x64 installer](https://github.com/joasadhae/airbridge/releases/download/v0.2.3/AirBridge-Setup-0.2.3-x64.exe) | 64-bit Windows 10 or 11 |
| Android | [Signed Android APK](https://github.com/joasadhae/airbridge/releases/download/v0.2.3/AirBridge-0.2.3-android.apk) | Android 8.0 or later |

Connect both devices to the same trusted Wi-Fi network. No USB cable, Android Studio, or developer tools are needed.

## Install

### Windows

1. If AirBridge is already running, right-click its system tray icon and select **Quit AirBridge**.
2. Run the downloaded installer and follow its prompts. The installer includes the .NET desktop runtime and installs for your Windows account.
3. Open **AirBridge** from the Start menu. By default, Windows starts it in the background when you sign in. Click the tray icon to open the window. By default, closing the window keeps AirBridge running; **Quit AirBridge** stops it. Use **Settings** to change startup, starting minimized, and close-to-tray behavior.

The Windows installer is unsigned, so Windows may show an unknown-publisher warning. Download it from the release above and compare the SHA-256 hash with [SHA256SUMS.txt](https://github.com/joasadhae/airbridge/releases/download/v0.2.3/SHA256SUMS.txt) before running it if you want to verify the download.

To check the installer, open PowerShell in your download folder and run:

```powershell
Get-FileHash .\AirBridge-Setup-0.2.3-x64.exe -Algorithm SHA256
```

Compare the **Hash** value with the line for that filename in `SHA256SUMS.txt`.

### Android

1. Download the signed APK on your phone and open it from Downloads or your file manager.
2. If Android asks for permission to install apps from that browser or file manager, enable **Allow from this source**, then return to the APK and tap **Install**. You can turn that permission off afterward.
3. Open **AirBridge**.

If you previously installed a development or debug APK, Android may refuse to update it because it uses a different signing key. Uninstall the old app first, install the release APK, then pair again. Uninstalling clears the old Android app's settings, pairing, and transfer history.

## Pair and connect

1. Open **Pairing** in AirBridge on Windows.
2. Select **Show QR code** in Windows. On Android, open **Pairing → Scan QR**, tap **Scan Windows QR code**, and scan it. For manual pairing, select **Use manual code** in Windows, enter the eight digits on Android, and tap **Pair devices**. Both methods expire after two minutes.
3. On Android, open **Settings** and enable **Background connectivity**, then allow the requested nearby-device and notification permissions.
4. Wait for **Connected**. Pairing is saved, so the next connection normally happens automatically while both apps are running and on the same network.

AirBridge pairs one phone with one PC. To pair again or switch phones, select **Reset pairing** on Windows and **Forget Windows** in the Android app's menu, then repeat the steps above.

## Send and receive files

- **Windows to Android:** Select **Send files**, drop a file onto the Windows window, or right-click a file in Explorer and select **Send to AirBridge**. On Windows 11, the command may appear under **Show more options**.
- **Android to Windows:** Select **Send a file** on Android **Home**, or use another app's **Share** menu and select **AirBridge**.
- **On the receiving device:** Open the incoming-file notification, select **Choose save location**, then save or decline. Windows suggests **Downloads\AirBridge** by default. Windows **Settings** lets you change that folder. Both apps offer optional automatic saving from the paired device.

Open **Transfers** for the queue and history. Use **Pause sending** on the sending device to pause an active file, or **Pause queue** to hold waiting files. The apps can automatically retry an approved transfer after a brief disconnect. If a transfer still shows as interrupted, use **Send again** from its history. A retained partial can be reused within its recovery window.

## Share clipboard text

- **Windows to Android:** In Windows **Overview**, **Clipboard sync** starts enabled. On Android, turn on **Settings → Receive clipboard from PC** to accept incoming text.
- **Android to Windows:** Turn on **Auto-send clipboard text** in Android **Settings**, then return to AirBridge after copying. You can also use **Send current clipboard** or share text to **AirBridge** from another app. Turn on **Receive copied text from Android** on the Windows **Clipboard** page.

Android restricts clipboard reads while another app is in front. Turn off clipboard sharing before copying passwords, recovery codes, or other sensitive text.

## Troubleshooting

| Problem | What to check |
| --- | --- |
| The devices stay disconnected | Check that both are on the same Wi-Fi and that Android background discovery is running. Guest Wi-Fi may block devices from reaching one another. If Windows Firewall prompts you on a trusted private network, allow AirBridge on that network. |
| Windows says the phone is already paired | Reset pairing on Windows, forget the PC on Android, then use the new code. |
| A file offer never appears | Check the receiver's notifications and confirm the apps are connected. On Windows, also check the tray and make sure the app is still running. |
| Windows opens no window at sign-in | Open the AirBridge tray icon, including the hidden icons area, or launch it from the Start menu. |
| Android stops reconnecting in the background | Reopen AirBridge and check **Settings → Start background discovery**. Your phone's battery settings may limit background activity. |

## Privacy and security

AirBridge sends files and clipboard text over an encrypted local connection between paired devices. Received files live in the chosen folder, where your normal device permissions and backup settings apply. Transfer history can retain filenames and paths. Keep pairing codes private and use a trusted local network. This prerelease's pairing protocol has not been independently audited.

## Build from source

- [Windows installer and Android release build instructions](packaging/README.md)
- [Architecture](docs/architecture.md)
- [Protocol](docs/protocol.md)
