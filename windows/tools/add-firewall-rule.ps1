<#
.SYNOPSIS
    Adds inbound Windows Defender Firewall rules for TodoAssistant LAN Sync.
.DESCRIPTION
    Idempotently creates or updates inbound Windows Firewall rules allowing:
      - TCP 52817 (HTTP/WebSocket LAN sync server)
      - UDP 52818 (UDP broadcast discovery fallback)
    Defaults to the Private network profile per spec/protocol.md.
    Must be run from an elevated (Administrator) PowerShell session.
#>
[CmdletBinding()]
param(
    [int]$TcpPort = 52817,
    [int]$UdpPort = 52818,
    [ValidateSet('Private', 'Private,Public', 'Any')]
    [string]$Profile = 'Private',
    [string]$Program = ''
)

$ErrorActionPreference = 'Stop'

$currentIdentity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($currentIdentity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Error "This script requires Administrator privileges. Please run PowerShell as Administrator."
    exit 1
}

$profiles = if ($Profile -eq 'Any') { @('Any') } else { $Profile.Split(',') }

function Set-TodoAssistantRule {
    param(
        [string]$DisplayName,
        [string]$Protocol,
        [int]$Port,
        [string]$Description
    )

    $existing = Get-NetFirewallRule -DisplayName $DisplayName -ErrorAction SilentlyContinue
    if ($existing) {
        Write-Host "Updating existing firewall rule: $DisplayName ($Protocol/$Port, Profile=$Profile)"
        $existing | Remove-NetFirewallRule
    }
    else {
        Write-Host "Creating firewall rule: $DisplayName ($Protocol/$Port, Profile=$Profile)"
    }

    $ruleParams = @{
        DisplayName = $DisplayName
        Name        = $DisplayName
        Direction   = 'Inbound'
        Action      = 'Allow'
        Protocol    = $Protocol
        LocalPort   = $Port
        Profile     = $profiles
        Enabled     = 'True'
        Description = $Description
    }
    if (-not [string]::IsNullOrWhiteSpace($Program) -and (Test-Path $Program)) {
        $ruleParams['Program'] = $Program
    }

    New-NetFirewallRule @ruleParams | Out-Null
}

Set-TodoAssistantRule `
    -DisplayName "TodoAssistant LAN Sync (TCP)" `
    -Protocol "TCP" `
    -Port $TcpPort `
    -Description "Allow inbound LAN HTTP/WebSocket sync connections to TodoAssistant."

Set-TodoAssistantRule `
    -DisplayName "TodoAssistant LAN Sync (UDP)" `
    -Protocol "UDP" `
    -Port $UdpPort `
    -Description "Allow inbound LAN UDP discovery broadcasts to TodoAssistant."

Write-Host ""
Write-Host "Windows Firewall rules configured successfully:" -ForegroundColor Green
Get-NetFirewallRule -DisplayName "TodoAssistant LAN Sync*" |
    Select-Object DisplayName, Enabled, Direction, Action, Profile |
    Format-Table -AutoSize
