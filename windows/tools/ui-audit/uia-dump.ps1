<#
.SYNOPSIS
    Dumps the Windows UI Automation (UIA) tree for a target window handle and summarizes
    unnamedInteractive, clippedRight, and zeroSize metrics.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [Int64]$WindowHandle,
    [Parameter(Mandatory = $true)]
    [string]$OutPath
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes

$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]$WindowHandle)
if ($null -eq $root) {
    throw "Could not obtain AutomationElement for HWND $WindowHandle"
}

$rootRect = $root.Current.BoundingRectangle
$walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
$interactiveTypes = @(
    "ControlType.Button",
    "ControlType.CheckBox",
    "ControlType.ComboBox",
    "ControlType.Edit",
    "ControlType.Hyperlink",
    "ControlType.ListItem",
    "ControlType.MenuItem",
    "ControlType.RadioButton",
    "ControlType.Slider",
    "ControlType.TabItem"
)

$lines = New-Object System.Collections.Generic.List[string]
$stats = @{
    totalNodes = 0
    unnamedInteractive = 0
    clippedRight = 0
    zeroSize = 0
}

function Walk-Tree([System.Windows.Automation.AutomationElement]$el, [int]$depth) {
    if ($null -eq $el -or $depth -gt 24) { return }
    try {
        $c = $el.Current
        $stats.totalNodes++
        $ct = $c.ControlType.ProgrammaticName
        $name = if ($null -ne $c.Name) { $c.Name.Replace("`r", " ").Replace("`n", " ").Trim() } else { "" }
        $aid = if ($null -ne $c.AutomationId) { $c.AutomationId } else { "" }
        $r = $c.BoundingRectangle

        $isZero = [double]::IsInfinity($r.Width) -or [double]::IsNaN($r.Width) -or ($r.Width -le 0 -and $r.Height -le 0)
        if ($isZero -and -not $c.IsOffscreen) { $stats.zeroSize++ }

        $isClipped = (-not $isZero) -and (-not $c.IsOffscreen) -and ($r.Right -gt ($rootRect.Right + 2))
        if ($isClipped) { $stats.clippedRight++ }

        $isUnnamed = ($interactiveTypes -contains $ct) -and [string]::IsNullOrWhiteSpace($name) -and (-not $c.IsOffscreen)
        if ($isUnnamed) { $stats.unnamedInteractive++ }

        $indent = "  " * $depth
        $flags = @()
        if ($isUnnamed) { $flags += "UNNAMED" }
        if ($isClipped) { $flags += "CLIPPED_R" }
        if ($c.IsOffscreen) { $flags += "OFFSCREEN" }
        $flagStr = if ($flags.Count -gt 0) { " [" + ($flags -join ",") + "]" } else { "" }

        $rectStr = if ($isZero) { "0x0" } else { "{0},{1} {2}x{3}" -f [int]$r.X, [int]$r.Y, [int]$r.Width, [int]$r.Height }
        $lines.Add(("{0}{1} aid='{2}' name='{3}' ({4}){5}" -f $indent, $ct.Replace("ControlType.", ""), $aid, $name, $rectStr, $flagStr))

        $child = $walker.GetFirstChild($el)
        while ($null -ne $child) {
            Walk-Tree $child ($depth + 1)
            $child = $walker.GetNextSibling($child)
        }
    }
    catch {
        # Ignore transient UIA element disappearance
    }
}

Walk-Tree $root 0

$header = "SUMMARY totalNodes=$($stats.totalNodes) unnamedInteractive=$($stats.unnamedInteractive) clippedRight=$($stats.clippedRight) zeroSize=$($stats.zeroSize)"
$lines.Insert(0, $header)
$outDir = Split-Path -Parent $OutPath
if (-not [string]::IsNullOrWhiteSpace($outDir)) {
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
}
Set-Content -Path $OutPath -Value $lines -Encoding UTF8

[PSCustomObject]$stats
