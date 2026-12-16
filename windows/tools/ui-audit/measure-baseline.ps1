<#
.SYNOPSIS
    Measures cold-start time, working set, thread/handle count, and DB size against an isolated demo instance.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ExePath,
    [Parameter(Mandatory = $true)]
    [string]$OutPath,
    [string]$DemoDataDir = (Join-Path $env:TEMP "todoassistant-perf-baseline")
)

$ErrorActionPreference = "Stop"
$buildScript = Join-Path $PSScriptRoot "..\fixtures\build-demo-db.ps1"
& powershell -NoProfile -ExecutionPolicy Bypass -File $buildScript -OutDir $DemoDataDir -Theme light
if ($LASTEXITCODE -ne 0) { throw "Failed to generate demo DB" }

$sw = [System.Diagnostics.Stopwatch]::StartNew()
$proc = Start-Process -FilePath $ExePath -ArgumentList @("--data-dir", $DemoDataDir, "--no-tray") -PassThru
try {
    for ($i = 0; $i -lt 80; $i++) {
        $proc.Refresh()
        if ($proc.HasExited) { throw "Process exited early: $($proc.ExitCode)" }
        if ($proc.MainWindowHandle -ne [IntPtr]::Zero) { break }
        Start-Sleep -Milliseconds 100
    }
    $windowReadyMs = $sw.ElapsedMilliseconds
    Start-Sleep -Seconds 3
    $proc.Refresh()

    $dbPath = Join-Path $DemoDataDir "todoassistant.db"
    $dbBytes = if (Test-Path $dbPath) { (Get-Item $dbPath).Length } else { 0 }
    $tracePath = Join-Path $DemoDataDir "startup-trace.log"
    $traceLines = if (Test-Path $tracePath) { @(Get-Content $tracePath | ForEach-Object { [string]$_ }) } else { @() }

    $metrics = [PSCustomObject]@{
        measuredAt = (Get-Date).ToString("o")
        exePath = $ExePath
        windowReadyMs = $windowReadyMs
        workingSetMB = [Math]::Round($proc.WorkingSet64 / 1MB, 2)
        privateMemoryMB = [Math]::Round($proc.PrivateMemorySize64 / 1MB, 2)
        threadCount = $proc.Threads.Count
        handleCount = $proc.HandleCount
        cpuSeconds = [Math]::Round($proc.TotalProcessorTime.TotalSeconds, 3)
        demoDbKB = [Math]::Round($dbBytes / 1KB, 1)
        startupTrace = $traceLines
    }

    $outDir = Split-Path -Parent $OutPath
    if (-not [string]::IsNullOrWhiteSpace($outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }
    $metrics | ConvertTo-Json -Depth 4 | Set-Content -Path $OutPath -Encoding UTF8
    $metrics | Format-List
}
finally {
    if (-not $proc.HasExited) {
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
    }
}
