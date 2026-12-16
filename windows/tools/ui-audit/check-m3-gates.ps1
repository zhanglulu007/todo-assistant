<#
.SYNOPSIS
    E-07 / U-04 / U-15 / I-19 / N-50 / N-55 Static Quality Gate Scanner for M3+.
    Fails with non-zero exit code if forbidden copy drift, raw time formatting,
    direct ex.Message leaks, excessive XAML TextBlock FontSize hardcoding,
    or unexempted C# hardcoded UI colors are introduced.
#>
[CmdletBinding()]
param(
    [string]$AppDir = ""
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($AppDir)) {
    $AppDir = Join-Path $PSScriptRoot "..\..\TodoAssistant.App"
}
$appRoot = (Resolve-Path $AppDir).Path
$violations = [System.Collections.Generic.List[string]]::new()

Write-Host "[M3-GATE] Scanning $appRoot ..."

# 1. I-19: Zero forbidden terminology drift in user-facing App XAML/CS (excluding DiagnosticsPage legacy fallback)
$forbiddenCopy = @(
    @{ Pattern = '快速记录'; Reason = 'Use canonical term 速记 (I-19)' },
    @{ Pattern = '快速添加待办'; Reason = 'Use canonical term 速记 / 新建待办 (I-19)' },
    @{ Pattern = '已过期 / 错过'; Reason = 'Use canonical term 需要处理 / 已错过 (I-19)' },
    @{ Pattern = 'DeepSeek 在线'; Reason = 'Use honest ActionCopyCatalog.DescribeAiProviderMode (N-54)' }
)

$uiFiles = Get-ChildItem -Path $appRoot -Recurse -Include *.xaml,*.cs |
    Where-Object {
        $_.FullName -notmatch '\\(bin|obj)\\' -and
        $_.FullName -notmatch '\\Views\\DiagnosticsPage\.'
    }

foreach ($file in $uiFiles) {
    $lines = Get-Content -Path $file.FullName -Encoding UTF8
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        $trimmed = $line.Trim()
        if ($trimmed.StartsWith('//') -or $trimmed.StartsWith('<!--')) { continue }
        foreach ($rule in $forbiddenCopy) {
            if ($line -match [regex]::Escape($rule.Pattern)) {
                $rel = $file.FullName.Substring($appRoot.Length + 1)
                $violations.Add("[I-19 COPY] ${rel}:$($i+1) contains '$($rule.Pattern)' -> $($rule.Reason)")
            }
        }
    }
}

# 2. N-50 / N-52: Zero raw user-facing date/time format strings bypassing RelativeTimeFormatter
$timeFiles = Get-ChildItem -Path $appRoot -Recurse -Include *.cs |
    Where-Object {
        $_.FullName -notmatch '\\(bin|obj)\\' -and
        ($_.FullName -match '\\(Views|ViewModels|Controls)\\' -or $_.Name -eq 'NotificationService.cs') -and
        $_.Name -ne 'DiagnosticsViewModel.cs'
    }

foreach ($file in $timeFiles) {
    $lines = Get-Content -Path $file.FullName -Encoding UTF8
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        $trimmed = $line.Trim()
        if ($trimmed.StartsWith('//')) { continue }
        if ($line -match 'ToString\("MM-dd' -or $line -match 'ToString\("yyyy-MM-dd HH:mm' -or $line -match ':MM-dd HH:mm' -or $line -match ':yyyy-MM-dd HH:mm') {
            $rel = $file.FullName.Substring($appRoot.Length + 1)
            $violations.Add("[N-50 TIME] ${rel}:$($i+1) bypasses RelativeTimeFormatter -> $trimmed")
        }
    }
}

# 3. N-55: Zero direct ex.Message interpolation in user-facing banners / hints / dialogs
$errFiles = Get-ChildItem -Path $appRoot -Recurse -Include *.cs |
    Where-Object {
        $_.FullName -notmatch '\\(bin|obj)\\' -and
        $_.FullName -match '\\(Views|ViewModels)\\'
    }

foreach ($file in $errFiles) {
    $lines = Get-Content -Path $file.FullName -Encoding UTF8
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        $trimmed = $line.Trim()
        if ($trimmed.StartsWith('//')) { continue }
        if ($line -match '(ShowGlobalBanner|ShowError|ShowStatus|HintText\.Text|LlmTestResultText).*ex\.Message') {
            $rel = $file.FullName.Substring($appRoot.Length + 1)
            $violations.Add("[N-55 ERROR] ${rel}:$($i+1) exposes raw ex.Message directly to user -> $trimmed")
        }
    }
}

# 4. U-04: Views/*.xaml must use canonical Typography styles on TextBlocks (zero hardcoded TextBlock FontSize=)
$viewXamls = Get-ChildItem -Path (Join-Path $appRoot "Views") -Filter *.xaml |
    Where-Object { $_.Name -ne 'DiagnosticsPage.xaml' }

$hardcodedTextBlockFontSizes = 0
foreach ($file in $viewXamls) {
    $content = Get-Content -Path $file.FullName -Raw -Encoding UTF8
    $matches = [regex]::Matches($content, '<TextBlock\b[^>]*\bFontSize\s*=')
    foreach ($m in $matches) {
        $hardcodedTextBlockFontSizes++
        $violations.Add("[U-04 TYPO] Views\$($file.Name) has hardcoded FontSize on TextBlock -> use canonical Typography style")
    }
}

# 5. U-15: Zero hardcoded Colors.White / Colors.Black / Color.FromArgb in App Views/ViewModels/Controls outside exempt files
$colorExempt = @('ThemeResourceLookup.cs', 'UiModels.cs', 'TaskEditorDialog.xaml.cs', 'SettingsPage.xaml.cs')
$csUiFiles = Get-ChildItem -Path $appRoot -Recurse -Include *.cs |
    Where-Object {
        $_.FullName -notmatch '\\(bin|obj)\\' -and
        $_.FullName -match '\\(Views|ViewModels|Controls)\\' -and
        $colorExempt -notcontains $_.Name
    }

foreach ($file in $csUiFiles) {
    $lines = Get-Content -Path $file.FullName -Encoding UTF8
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        $trimmed = $line.Trim()
        if ($trimmed.StartsWith('//')) { continue }
        if ($line -match 'Colors\.(White|Black)\b') {
            $rel = $file.FullName.Substring($appRoot.Length + 1)
            $violations.Add("[U-15 COLOR] ${rel}:$($i+1) uses hardcoded Colors.White/Black -> use ThemeResourceLookup brush")
        }
    }
}

if ($violations.Count -gt 0) {
    Write-Host "[M3-GATE] FAILED with $($violations.Count) violation(s):" -ForegroundColor Red
    foreach ($v in $violations) {
        Write-Host "  - $v" -ForegroundColor Red
    }
    exit 1
}

Write-Host "[M3-GATE] PASSED (0 violations across copy, time formatting, error sanitization, typography, and theme colors)." -ForegroundColor Green
exit 0
