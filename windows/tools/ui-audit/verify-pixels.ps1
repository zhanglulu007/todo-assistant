<#
.SYNOPSIS
    Verifies UI screenshots against pixel-assert.json design-token expectations.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ScreenshotsDir,
    [string]$SpecPath = "",
    [string]$OutJson = ""
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($SpecPath)) {
    $SpecPath = Join-Path $PSScriptRoot "pixel-assert.json"
}
Add-Type -AssemblyName System.Drawing

function Parse-HexColor([string]$hex) {
    $clean = $hex.TrimStart('#')
    return @{
        R = [Convert]::ToInt32($clean.Substring(0, 2), 16)
        G = [Convert]::ToInt32($clean.Substring(2, 2), 16)
        B = [Convert]::ToInt32($clean.Substring(4, 2), 16)
    }
}

function Format-Hex([int]$r, [int]$g, [int]$b) {
    return ("#{0:X2}{1:X2}{2:X2}" -f $r, $g, $b)
}

$spec = Get-Content $SpecPath -Raw -Encoding UTF8 | ConvertFrom-Json
$results = @()
$passedCount = 0

foreach ($check in $spec.checks) {
    $imgPath = Join-Path $ScreenshotsDir $check.image
    if (-not (Test-Path $imgPath)) {
        $results += [PSCustomObject]@{
            id = $check.id
            passed = $false
            detail = "Missing image: $($check.image)"
        }
        continue
    }

    $bmp = [System.Drawing.Bitmap]::FromFile($imgPath)
    try {
        $x0 = [Math]::Max(0, [int]($bmp.Width * $check.region.xPct))
        $y0 = [Math]::Max(0, [int]($bmp.Height * $check.region.yPct))
        $x1 = [Math]::Min($bmp.Width - 1, [int]($bmp.Width * ($check.region.xPct + $check.region.wPct)))
        $y1 = [Math]::Min($bmp.Height - 1, [int]($bmp.Height * ($check.region.yPct + $check.region.hPct)))
        $step = 2

        if ($check.mode -eq "region_median") {
            $rs = New-Object System.Collections.Generic.List[int]
            $gs = New-Object System.Collections.Generic.List[int]
            $bs = New-Object System.Collections.Generic.List[int]
            for ($y = $y0; $y -le $y1; $y += $step) {
                for ($x = $x0; $x -le $x1; $x += $step) {
                    $c = $bmp.GetPixel($x, $y)
                    $rs.Add($c.R); $gs.Add($c.G); $bs.Add($c.B)
                }
            }
            $rs.Sort(); $gs.Sort(); $bs.Sort()
            $mid = [int]($rs.Count / 2)
            $mr = $rs[$mid]; $mg = $gs[$mid]; $mb = $bs[$mid]
            $exp = Parse-HexColor $check.expectedHex
            $tol = [int]$check.tolerance
            $diff = [Math]::Max([Math]::Abs($mr - $exp.R), [Math]::Max([Math]::Abs($mg - $exp.G), [Math]::Abs($mb - $exp.B)))
            $ok = $diff -le $tol
            $detail = "median=$(Format-Hex $mr $mg $mb), expected=$($check.expectedHex), maxDiff=$diff (tol=$tol)"
        }
        elseif ($check.mode -eq "region_contains_hex") {
            $exp = Parse-HexColor $check.expectedHex
            $tol = [int]$check.tolerance
            $total = 0
            $matches = 0
            for ($y = $y0; $y -le $y1; $y += $step) {
                for ($x = $x0; $x -le $x1; $x += $step) {
                    $total++
                    $c = $bmp.GetPixel($x, $y)
                    $diff = [Math]::Max([Math]::Abs($c.R - $exp.R), [Math]::Max([Math]::Abs($c.G - $exp.G), [Math]::Abs($c.B - $exp.B)))
                    if ($diff -le $tol) { $matches++ }
                }
            }
            $pct = if ($total -gt 0) { [Math]::Round(($matches * 100.0) / $total, 3) } else { 0.0 }
            $ok = $pct -ge [double]$check.minMatchPct
            $detail = "matched=$pct% ($matches/$total px within tol=$tol of $($check.expectedHex), min=$($check.minMatchPct)%)"
        }
        elseif ($check.mode -eq "region_max_luma") {
            $rs = New-Object System.Collections.Generic.List[int]
            $gs = New-Object System.Collections.Generic.List[int]
            $bs = New-Object System.Collections.Generic.List[int]
            for ($y = $y0; $y -le $y1; $y += $step) {
                for ($x = $x0; $x -le $x1; $x += $step) {
                    $c = $bmp.GetPixel($x, $y)
                    $rs.Add($c.R); $gs.Add($c.G); $bs.Add($c.B)
                }
            }
            $rs.Sort(); $gs.Sort(); $bs.Sort()
            $mid = [int]($rs.Count / 2)
            $mr = $rs[$mid]; $mg = $gs[$mid]; $mb = $bs[$mid]
            $maxCh = [Math]::Max($mr, [Math]::Max($mg, $mb))
            $ok = $maxCh -le [int]$check.maxChannelValue
            $detail = "median=$(Format-Hex $mr $mg $mb), maxChannel=$maxCh (limit=$($check.maxChannelValue))"
        }
        else {
            $ok = $false
            $detail = "Unknown mode: $($check.mode)"
        }

        if ($ok) { $passedCount++ }
        $results += [PSCustomObject]@{
            id = $check.id
            passed = $ok
            detail = $detail
        }
    }
    finally {
        $bmp.Dispose()
    }
}

$totalChecks = $results.Count
Write-Host "=== Pixel Assertions: $passedCount / $totalChecks PASSED ===" -ForegroundColor $(if ($passedCount -eq $totalChecks) { "Green" } else { "Yellow" })
foreach ($r in $results) {
    $tag = if ($r.passed) { "[PASS]" } else { "[FAIL]" }
    $color = if ($r.passed) { "Green" } else { "Red" }
    Write-Host ("{0} {1,-22} {2}" -f $tag, $r.id, $r.detail) -ForegroundColor $color
}

if (-not [string]::IsNullOrWhiteSpace($OutJson)) {
    $report = [PSCustomObject]@{
        passed = $passedCount
        total = $totalChecks
        checks = $results
    }
    $report | ConvertTo-Json -Depth 4 | Set-Content -Path $OutJson -Encoding UTF8
}

if ($passedCount -lt $totalChecks) {
    exit 1
}
exit 0
