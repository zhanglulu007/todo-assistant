<#
.SYNOPSIS
    Builds, verifies, and packages an official TodoAssistant release (Android APK + Windows x64 self-contained ZIP + optional Shizuku APK).
.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 1.6.0
    powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 1.6.0 -ShizukuApkPath "path\to\shizuku-v13.6.0-release.apk"
    powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 1.6.0 -DeployWindows
#>
[CmdletBinding()]
param(
    [string]$Version = "1.6.0",
    [string]$ShizukuApkPath = "",
    [switch]$SkipTests,
    [switch]$DeployWindows,
    [string]$WindowsInstallDir = (Join-Path $env:LOCALAPPDATA "Programs\TodoAssistant"),
    [switch]$StartWindowsInBackground
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$releaseDir = Join-Path $repoRoot "releases\v$Version"
$winStageDir = Join-Path $releaseDir "TodoAssistant-Windows-x64-v$Version"
$winZipPath = Join-Path $releaseDir "TodoAssistant-Windows-x64-v$Version.zip"
$apkOutPath = Join-Path $releaseDir "TodoAssistant-Android-v$Version.apk"
$checksumPath = Join-Path $releaseDir "SHA256SUMS.txt"

Push-Location $repoRoot
try {
    if (-not $SkipTests) {
        Write-Host "=== [1/5] Running Windows Core & Presentation Tests, M3 Gates & SyncFuzzer ===" -ForegroundColor Cyan
        dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj -c Release
        if ($LASTEXITCODE -ne 0) { throw "Windows Core unit tests failed." }

        dotnet test windows/TodoAssistant.Presentation.Tests/TodoAssistant.Presentation.Tests.csproj -c Release
        if ($LASTEXITCODE -ne 0) { throw "Windows Presentation unit tests failed." }

        powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\ui-audit\check-m3-gates.ps1
        if ($LASTEXITCODE -ne 0) { throw "Windows M3 static quality gates failed." }

        powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\ui-audit\check-golden-vectors.ps1
        if ($LASTEXITCODE -ne 0) { throw "Cross-platform golden vector completeness gate failed." }

        dotnet run --project tools/sync-fuzzer/SyncFuzzer.csproj -c Release -- --seed 20261128 --rounds 250 --clients 2
        if ($LASTEXITCODE -ne 0) { throw "SyncFuzzer failed." }

        Write-Host "=== [2/5] Running Android Unit Tests & Lint ===" -ForegroundColor Cyan
        Push-Location android
        try {
            .\gradlew.bat testDebugUnitTest lintDebug --no-configuration-cache --console=plain
            if ($LASTEXITCODE -ne 0) { throw "Android unit tests or lint failed." }
        } finally {
            Pop-Location
        }
    }

    if (Test-Path $releaseDir) {
        Remove-Item $releaseDir -Recurse -Force
    }
    New-Item -ItemType Directory -Path $releaseDir -Force | Out-Null

    Write-Host "=== [3/5] Building Android Release APK (v$Version) ===" -ForegroundColor Cyan
    Push-Location android
    try {
        .\gradlew.bat assembleRelease --no-configuration-cache --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Android assembleRelease failed." }
    } finally {
        Pop-Location
    }

    $builtApk = Join-Path $repoRoot "android\app\build\outputs\apk\release\app-release.apk"
    if (-not (Test-Path $builtApk)) { throw "Expected Release APK not found at $builtApk" }
    Copy-Item $builtApk $apkOutPath -Force

    Write-Host "=== [4/5] Publishing Windows x64 Self-Contained Release (v$Version) ===" -ForegroundColor Cyan
    dotnet publish windows/TodoAssistant.App/TodoAssistant.App.csproj -c Release -p:Platform=x64 -o $winStageDir
    if ($LASTEXITCODE -ne 0) { throw "Windows dotnet publish failed." }

    # Remove debug symbols from distributable package to keep ZIP compact
    Get-ChildItem $winStageDir -Filter "*.pdb" -Recurse | Remove-Item -Force -ErrorAction SilentlyContinue

    if (Test-Path $winZipPath) { Remove-Item $winZipPath -Force }
    Compress-Archive -Path (Join-Path $winStageDir "*") -DestinationPath $winZipPath -CompressionLevel Optimal

    $bundledFiles = @($apkOutPath, $winZipPath)
    if (-not [string]::IsNullOrWhiteSpace($ShizukuApkPath)) {
        if (-not (Test-Path $ShizukuApkPath)) {
            throw "Shizuku APK not found at $ShizukuApkPath"
        }
        $shizukuOutPath = Join-Path $releaseDir (Split-Path -Leaf $ShizukuApkPath)
        Copy-Item $ShizukuApkPath $shizukuOutPath -Force
        $bundledFiles += $shizukuOutPath
        Write-Host "Bundled Shizuku APK: $shizukuOutPath" -ForegroundColor Green
    }

    Write-Host "=== [5/5] Generating SHA-256 Checksums ===" -ForegroundColor Cyan
    $hashes = @(
        $bundledFiles | ForEach-Object { Get-FileHash -Path $_ -Algorithm SHA256 }
    ) | ForEach-Object {
        "$($_.Hash.ToLowerInvariant())  $(Split-Path -Leaf $_.Path)"
    }
    Set-Content -Path $checksumPath -Value $hashes -Encoding UTF8

    if (Test-Path (Join-Path $repoRoot "CHANGELOG.md")) {
        $changelogSrc = Join-Path $repoRoot "CHANGELOG.md"
        Copy-Item $changelogSrc (Join-Path $releaseDir "CHANGELOG.md") -Force

        # E-07b: Auto-extract the current version section from CHANGELOG.md into RELEASE_NOTES.md
        $clLines = Get-Content -Path $changelogSrc -Encoding UTF8
        $escapedVer = [regex]::Escape($Version)
        $sectionLines = [System.Collections.Generic.List[string]]::new()
        $inSection = $false
        foreach ($line in $clLines) {
            if (-not $inSection) {
                if ($line -match "^##\s+\[$escapedVer\]") {
                    $inSection = $true
                    $sectionLines.Add($line)
                }
            } else {
                if ($line -match "^##\s+\[" -or $line.Trim() -eq "---") {
                    break
                }
                $sectionLines.Add($line)
            }
        }
        if ($sectionLines.Count -gt 0) {
            Set-Content -Path (Join-Path $releaseDir "RELEASE_NOTES.md") -Value $sectionLines -Encoding UTF8
        }
    }

    if ($DeployWindows) {
        Write-Host "=== Deploying Windows Release to $WindowsInstallDir ===" -ForegroundColor Cyan
        $running = Get-Process -Name "TodoAssistant.App" -ErrorAction SilentlyContinue
        if ($running) {
            Write-Host "Stopping running TodoAssistant.App process(es)..."
            $running | Stop-Process -Force
            Start-Sleep -Seconds 2
        }

        if (Test-Path $WindowsInstallDir) {
            Remove-Item $WindowsInstallDir -Recurse -Force
        }
        New-Item -ItemType Directory -Path $WindowsInstallDir -Force | Out-Null
        Copy-Item -Path (Join-Path $winStageDir "*") -Destination $WindowsInstallDir -Recurse -Force

        $installedExe = Join-Path $WindowsInstallDir "TodoAssistant.App.exe"
        $installedIco = Join-Path $WindowsInstallDir "Assets\app.ico"
        $startMenuLnk = Join-Path ([Environment]::GetFolderPath("Programs")) "待办助手.lnk"
        try {
            $wsh = New-Object -ComObject WScript.Shell
            $sc = $wsh.CreateShortcut($startMenuLnk)
            $sc.TargetPath = $installedExe
            $sc.WorkingDirectory = $WindowsInstallDir
            $sc.Description = "待办助手 TodoAssistant"
            if (Test-Path $installedIco) { $sc.IconLocation = "$installedIco,0" }
            $sc.Save()
            Write-Host "Updated Start Menu shortcut: $startMenuLnk"
        } catch {
            Write-Warning "Failed to create Start Menu shortcut: $($_.Exception.Message)"
        }

        if ($StartWindowsInBackground) {
            Start-Process -FilePath $installedExe -ArgumentList "--background" -WorkingDirectory $WindowsInstallDir
        } else {
            Start-Process -FilePath $installedExe -WorkingDirectory $WindowsInstallDir
        }
        Write-Host "Launched $installedExe" -ForegroundColor Green
    }

    Write-Host ""
    Write-Host "Release v$Version artifacts ready in: $releaseDir" -ForegroundColor Green
    Get-ChildItem $releaseDir -File | Select-Object Name, @{Name='SizeMB';Expression={[math]::Round($_.Length / 1MB, 2)}} | Format-Table -AutoSize
    Get-Content $checksumPath
}
finally {
    Pop-Location
}
