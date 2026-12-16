<#
.SYNOPSIS
    E-07b: Golden Test Vector Completeness Gate.
    Verifies that EVERY JSON vector file in `spec/vectors/` is actively referenced
    in BOTH Windows (`windows/TodoAssistant.Tests/`) and Android (`android/app/src/test/`)
    unit test suites, preventing cross-platform coverage drift (e.g. 8/9).
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = ""
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..\..")).Path
} else {
    $RepoRoot = (Resolve-Path $RepoRoot).Path
}

$vectorsDir = Join-Path $RepoRoot "spec\vectors"
$winTestsDir = Join-Path $RepoRoot "windows\TodoAssistant.Tests"
$androidTestsDir = Join-Path $RepoRoot "android\app\src\test"

if (-not (Test-Path $vectorsDir)) { throw "Vectors directory not found: $vectorsDir" }
if (-not (Test-Path $winTestsDir)) { throw "Windows tests directory not found: $winTestsDir" }
if (-not (Test-Path $androidTestsDir)) { throw "Android tests directory not found: $androidTestsDir" }

$vectorFiles = Get-ChildItem -Path $vectorsDir -Filter "*.json" -File | Sort-Object Name
if ($vectorFiles.Count -eq 0) {
    throw "No golden vector JSON files found in $vectorsDir"
}

$winCorpus = (Get-ChildItem -Path $winTestsDir -Recurse -Filter "*.cs" -File |
    Where-Object { $_.FullName -notmatch '\\(bin|obj)\\' } |
    ForEach-Object { Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8 }) -join "`n"

$androidCorpus = (Get-ChildItem -Path $androidTestsDir -Recurse -Include "*.kt","*.java" -File |
    ForEach-Object { Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8 }) -join "`n"

$missing = [System.Collections.Generic.List[string]]::new()
Write-Host "[VECTOR-GATE] Checking $($vectorFiles.Count) golden vectors across Windows & Android..."

foreach ($vf in $vectorFiles) {
    $name = $vf.Name
    $inWin = $winCorpus.Contains($name)
    $inAndroid = $androidCorpus.Contains($name)

    if (-not $inWin) {
        $missing.Add("Windows missing vector reference: $name")
    }
    if (-not $inAndroid) {
        $missing.Add("Android missing vector reference: $name")
    }

    $status = if ($inWin -and $inAndroid) { "OK (Win + Android)" } else { "MISSING (Win=$inWin, Android=$inAndroid)" }
    Write-Host ("  - {0,-32} {1}" -f $name, $status)
}

if ($missing.Count -gt 0) {
    Write-Host "[VECTOR-GATE] FAILED:" -ForegroundColor Red
    foreach ($m in $missing) {
        Write-Host "  - $m" -ForegroundColor Red
    }
    exit 1
}

Write-Host "[VECTOR-GATE] PASSED ($($vectorFiles.Count)/$($vectorFiles.Count) golden vectors verified on both Windows and Android)." -ForegroundColor Green
exit 0
