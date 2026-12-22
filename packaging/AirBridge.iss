[Setup]
AppId=AirBridge.Desktop
AppName=AirBridge
AppVersion={#AirBridgeVersion}
AppPublisher=AirBridge
DefaultDirName={localappdata}\Programs\AirBridge
DefaultGroupName=AirBridge
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
AppMutex=Local\AirBridge.Desktop
OutputDir={#OutputDir}
OutputBaseFilename=AirBridge-Setup-{#AirBridgeVersion}-x64
UninstallDisplayIcon={app}\AirBridge.Windows.exe
SetupIconFile=..\apps\windows\AirBridge.ico
Compression=lzma2
SolidCompression=yes
WizardStyle=modern

[Files]
Source: "{#PublishDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\AirBridge"; Filename: "{app}\AirBridge.Windows.exe"

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "AirBridge"; ValueData: """{app}\AirBridge.Windows.exe"" --background"; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\Classes\*\shell\Send to AirBridge"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\*\shell\Send to AirBridge\command"; ValueType: string; ValueData: """{app}\AirBridge.Windows.exe"" --send ""%1"""

[Run]
Filename: "{app}\AirBridge.Windows.exe"; Description: "Open AirBridge"; Flags: nowait postinstall skipifsilent
