param([string] $Compiler)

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
$output = Join-Path $root 'artifacts\windows'
$publish = Join-Path $output ("publish-" + [Guid]::NewGuid().ToString("N"))
try {
    dotnet publish $project -c Release -r win-x64 --self-contained true -o $publish
    if ($LASTEXITCODE -ne 0) { throw 'Windows publish failed.' }
    & $Compiler "/DAirBridgeVersion=$version" "/DPublishDir=$publish" "/DOutputDir=$output" (Join-Path $PSScriptRoot 'AirBridge.iss')
    if ($LASTEXITCODE -ne 0) { throw 'Installer compilation failed.' }
} finally {
    if (Test-Path -LiteralPath $publish) {
        $resolved = (Resolve-Path -LiteralPath $publish).Path
        if ((Split-Path -Parent $resolved) -eq (Resolve-Path -LiteralPath $output).Path) {
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    }
}
