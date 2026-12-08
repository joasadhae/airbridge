param(
    [string] $Compiler,
    [string] $SigningThumbprint,
    [string] $SignTool,
    [string] $TimestampUrl = "http://timestamp.digicert.com"
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$project = Join-Path $root 'apps\windows\AirBridge.Windows.csproj'
[xml] $projectXml = Get-Content -LiteralPath $project -Raw
$version = $projectXml.Project.PropertyGroup.Version
if (!$Compiler) {
    $Compiler = (Get-Command ISCC.exe -ErrorAction SilentlyContinue).Source
}
if (!$Compiler) {
    $Compiler = @(
        (Join-Path $env:LOCALAPPDATA 'Programs\Inno Setup 6\ISCC.exe')
        (Join-Path ${env:ProgramFiles(x86)} 'Inno Setup 6\ISCC.exe')
    ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
}
if (!$Compiler -or !(Test-Path -LiteralPath $Compiler)) {
    throw 'Install Inno Setup 6 or pass its ISCC.exe path with -Compiler.'
}
if ($SigningThumbprint) {
    $SigningThumbprint = ($SigningThumbprint -replace '\s', '').ToUpperInvariant()
    if ($SigningThumbprint -notmatch '^[A-F0-9]{40}$') { throw 'Use a 40-digit code-signing certificate thumbprint.' }
    $cert = Get-Item -LiteralPath "Cert:\CurrentUser\My\$SigningThumbprint" -ErrorAction Stop
    if (!$cert.HasPrivateKey -or $cert.NotBefore -gt (Get-Date) -or $cert.NotAfter -lt (Get-Date) -or
        $cert.EnhancedKeyUsageList.ObjectId -notcontains '1.3.6.1.5.5.7.3.3') {
        throw 'The certificate must be valid for code signing and have an accessible private key.'
    }
    if (!$SignTool) { $SignTool = (Get-Command signtool.exe -ErrorAction SilentlyContinue).Source }
    if (!$SignTool) {
        $sdkBin = Join-Path ${env:ProgramFiles(x86)} 'Windows Kits\10\bin'
        $SignTool = Get-ChildItem -LiteralPath $sdkBin -Directory -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending |
            ForEach-Object { Join-Path $_.FullName 'x64\signtool.exe' } |
            Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    }
    if (!$SignTool -or !(Test-Path -LiteralPath $SignTool)) {
        throw 'Install the Windows SDK signing tools or supply signtool.exe with -SignTool.'
    }
}

function Add-ReleaseSignature([string] $Path) {
    & $SignTool sign /sha1 $SigningThumbprint /fd SHA256 /tr $TimestampUrl /td SHA256 $Path
    if ($LASTEXITCODE -ne 0) { throw "Signing failed for $Path." }
    & $SignTool verify /pa $Path
    if ($LASTEXITCODE -ne 0) { throw "Signature verification failed for $Path." }
}

$output = Join-Path $root 'artifacts\windows'
$publish = Join-Path $output ("publish-" + [Guid]::NewGuid().ToString("N"))
try {
    dotnet publish $project -c Release -r win-x64 --self-contained true -o $publish
    if ($LASTEXITCODE -ne 0) { throw 'Windows publish failed.' }
    if ($SigningThumbprint) { Add-ReleaseSignature (Join-Path $publish 'AirBridge.Windows.exe') }
    & $Compiler "/DAirBridgeVersion=$version" "/DPublishDir=$publish" "/DOutputDir=$output" (Join-Path $PSScriptRoot 'AirBridge.iss')
    if ($LASTEXITCODE -ne 0) { throw 'Installer compilation failed.' }
    if ($SigningThumbprint) { Add-ReleaseSignature (Join-Path $output "AirBridge-Setup-$version-x64.exe") }
} finally {
    if (Test-Path -LiteralPath $publish) {
        $resolved = (Resolve-Path -LiteralPath $publish).Path
        if ((Split-Path -Parent $resolved) -eq (Resolve-Path -LiteralPath $output).Path) {
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    }
}
