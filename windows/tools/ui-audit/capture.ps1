<#
.SYNOPSIS
    Launches an isolated TodoAssistant.App instance against a demo data directory,
    captures Light & Dark screenshots of core pages + TaskEditorDialog, dumps UIA trees,
    and optionally runs pixel assertions.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ExePath,
    [Parameter(Mandatory = $true)]
    [string]$OutDir,
    [string]$DemoDataDir = (Join-Path $env:TEMP "todoassistant-audit-demo"),
    [switch]$RunPixelAssert
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Windows.Forms

Add-Type @"
using System;
using System.Runtime.InteropServices;

public static class AuditWin32
{
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }

    [DllImport("user32.dll")]
    public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    public static extern bool PrintWindow(IntPtr hWnd, IntPtr hdcBlt, uint nFlags);

    [DllImport("user32.dll")]
    public static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    public static extern bool PostMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    public static extern IntPtr SetProcessDpiAwarenessContext(IntPtr dpiContext);

    public const uint PW_RENDERFULLCONTENT = 0x00000002;
    public const uint WM_CLOSE = 0x0010;
}
"@

# Ensure GetWindowRect matches PrintWindow physical pixels on scaled monitors (125% / 150% DPI)
try { [void][AuditWin32]::SetProcessDpiAwarenessContext([IntPtr](-4)) } catch {}

function Capture-Window([IntPtr]$hwnd, [string]$filePath) {
    $rect = New-Object AuditWin32+RECT
    [void][AuditWin32]::GetWindowRect($hwnd, [ref]$rect)
    $w = [Math]::Max(1, $rect.Right - $rect.Left)
    $h = [Math]::Max(1, $rect.Bottom - $rect.Top)
    $bmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    try {
        $hdc = $g.GetHdc()
        try {
            $ok = [AuditWin32]::PrintWindow($hwnd, $hdc, [AuditWin32]::PW_RENDERFULLCONTENT)
        }
        finally {
            $g.ReleaseHdc($hdc)
        }
        if (-not $ok) {
            $g.CopyFromScreen($rect.Left, $rect.Top, 0, 0, (New-Object System.Drawing.Size($w, $h)))
        }
        $bmp.Save($filePath, [System.Drawing.Imaging.ImageFormat]::Png)
    }
    finally {
        $g.Dispose()
        $bmp.Dispose()
    }
}

function Send-KeysAndWait([IntPtr]$hwnd, [string]$keys, [int]$delayMs = 700) {
    [void][AuditWin32]::SetForegroundWindow($hwnd)
    Start-Sleep -Milliseconds 120
    [System.Windows.Forms.SendKeys]::SendWait($keys)
    Start-Sleep -Milliseconds $delayMs
}

function Run-ThemeCapture([string]$theme) {
    $buildScript = Join-Path $PSScriptRoot "..\fixtures\build-demo-db.ps1"
    $themeDataDir = Join-Path $DemoDataDir $theme
    & powershell -NoProfile -ExecutionPolicy Bypass -File $buildScript -OutDir $themeDataDir -Theme $theme
    if ($LASTEXITCODE -ne 0) { throw "Failed to build demo DB for theme=$theme" }

    $proc = Start-Process -FilePath $ExePath -ArgumentList @("--data-dir", $themeDataDir, "--no-tray") -PassThru
    try {
        $hwnd = [IntPtr]::Zero
        for ($i = 0; $i -lt 60; $i++) {
            $proc.Refresh()
            if ($proc.HasExited) { throw "App exited prematurely with code $($proc.ExitCode)" }
            if ($proc.MainWindowHandle -ne [IntPtr]::Zero) {
                $hwnd = $proc.MainWindowHandle
                break
            }
            Start-Sleep -Milliseconds 250
        }
        if ($hwnd -eq [IntPtr]::Zero) { throw "Timed out waiting for MainWindowHandle" }

        # Allow full initial XAML render + DB load
        Start-Sleep -Milliseconds 2200
        [void][AuditWin32]::SetForegroundWindow($hwnd)
        Start-Sleep -Milliseconds 400

        $uiaScript = Join-Path $PSScriptRoot "uia-dump.ps1"
        $uiaDir = Join-Path $OutDir "uia-dumps"
        New-Item -ItemType Directory -Path $uiaDir -Force | Out-Null

        if ($theme -eq "light") {
            Capture-Window $hwnd (Join-Path $OutDir "01-today-light.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "01-today-light.txt") | Out-Null

            Send-KeysAndWait $hwnd "^2" 900
            Capture-Window $hwnd (Join-Path $OutDir "02-all-tasks-light.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "02-all-tasks-light.txt") | Out-Null

            Send-KeysAndWait $hwnd "^3" 900
            Capture-Window $hwnd (Join-Path $OutDir "03-timer-light.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "03-timer-light.txt") | Out-Null

            Send-KeysAndWait $hwnd "^4" 900
            Capture-Window $hwnd (Join-Path $OutDir "04-ai-light.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "04-ai-light.txt") | Out-Null

            Send-KeysAndWait $hwnd "^6" 900
            Capture-Window $hwnd (Join-Path $OutDir "06-settings-light.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "06-settings-light.txt") | Out-Null

            Send-KeysAndWait $hwnd "^+d" 900
            Capture-Window $hwnd (Join-Path $OutDir "07-settings-advanced-light.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "07-settings-advanced-light.txt") | Out-Null
        }
        else {
            Capture-Window $hwnd (Join-Path $OutDir "10-today-dark.png")
            & $uiaScript -WindowHandle $hwnd.ToInt64() -OutPath (Join-Path $uiaDir "10-today-dark.txt") | Out-Null

            Send-KeysAndWait $hwnd "^2" 900
            Capture-Window $hwnd (Join-Path $OutDir "10b-all-tasks-dark.png")

            Send-KeysAndWait $hwnd "^6" 900
            Capture-Window $hwnd (Join-Path $OutDir "09-settings-dark.png")

            # Open TaskEditorDialog in dark mode to verify U-02 smoke layer
            Send-KeysAndWait $hwnd "^n" 900
            Capture-Window $hwnd (Join-Path $OutDir "13-task-editor-dialog-dark.png")
            Send-KeysAndWait $hwnd "{ESC}" 400
        }
    }
    finally {
        if (-not $proc.HasExited) {
            try { [void][AuditWin32]::PostMessage($proc.MainWindowHandle, [AuditWin32]::WM_CLOSE, [IntPtr]::Zero, [IntPtr]::Zero) } catch {}
            if (-not $proc.WaitForExit(3000)) {
                Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
            }
        }
    }
}

New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
Run-ThemeCapture "light"
Run-ThemeCapture "dark"

Write-Host "Captured Light & Dark audit screenshots to: $OutDir" -ForegroundColor Green

if ($RunPixelAssert) {
    $verifyScript = Join-Path $PSScriptRoot "verify-pixels.ps1"
    $jsonOut = Join-Path $OutDir "pixel-assert-report.json"
    & $verifyScript -ScreenshotsDir $OutDir -OutJson $jsonOut
    exit $LASTEXITCODE
}
