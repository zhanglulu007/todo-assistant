<#
.SYNOPSIS
    Generates a sanitized demo TodoAssistant data directory (14 tasks across 8 trigger types,
    2 active timers, 3 overdue items, 12 tags across 8 colors, 30-day completion history).
.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\fixtures\build-demo-db.ps1
    powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\fixtures\build-demo-db.ps1 -OutDir .\demo-data -Theme dark
#>
[CmdletBinding()]
param(
    [string]$OutDir = (Join-Path $env:TEMP "todoassistant-demo-data"),
    [ValidateSet("light", "dark", "system")]
    [string]$Theme = "light",
    [string]$SaveV1Fixture = ""
)

$ErrorActionPreference = "Stop"
$projPath = Join-Path $PSScriptRoot "DemoDbGenerator\DemoDbGenerator.csproj"

$runArgs = @("--out", $OutDir, "--theme", $Theme)
if (-not [string]::IsNullOrWhiteSpace($SaveV1Fixture)) {
    $runArgs += @("--save-v1-fixture", $SaveV1Fixture)
}

dotnet run --project $projPath -c Release -- @runArgs
if ($LASTEXITCODE -ne 0) {
    throw "DemoDbGenerator failed with exit code $LASTEXITCODE"
}
