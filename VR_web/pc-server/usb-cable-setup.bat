@echo off
setlocal
title VR Century - USB cable link setup

rem ===========================================================================
rem  One-time setup for streaming over the USB cable (phone: USB tethering).
rem
rem  Run it AFTER the cable is plugged in and "USB tethering" is switched on,
rem  so the phone's network adapter exists. It does two things:
rem
rem   1. Raises the interface metric of the phone's adapter to 100.
rem      Tethering makes Windows believe the phone is a way to the Internet,
rem      and with the automatic metric it often becomes the PREFERRED one:
rem      the PC's own traffic then goes out through the phone (mobile data
rem      used up, Wi-Fi sessions dropped). With a high metric the PC keeps
rem      using Wi-Fi for everything except the phone itself, which is still
rem      reached over the cable because it is on the cable's own subnet.
rem
rem   2. Makes sure the firewall lets the phone in on 47810/TCP and 47811/UDP
rem      on every network profile. Windows files the tethering adapter under
rem      "Public", where an allow-rule made for "Private" does not apply.
rem
rem  Needs administrator rights (it asks). Run it again if the phone shows up
rem  as a new adapter, e.g. another phone or another USB port.
rem ===========================================================================

net session >nul 2>&1
if errorlevel 1 (
  echo Asking for administrator rights...
  powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
  exit /b
)

powershell -NoProfile -ExecutionPolicy Bypass -Command "$p = (Get-Content -Raw -LiteralPath '%~f0') -split '(?m)^::PS1\r?\n', 2; Invoke-Expression $p[1]"
echo.
pause
exit /b

::PS1
$ErrorActionPreference = 'Stop'
$metric = 100
$pattern = 'Remote NDIS|RNDIS|UsbNcm|NCM Host|Internet Sharing|Tether|Android|Mobile Device Ethernet'

Write-Host ''
Write-Host '================================================================'
Write-Host '  VR CENTURY - USB cable link'
Write-Host '================================================================'

$usb = @(Get-NetAdapter | Where-Object { $_.Status -eq 'Up' -and $_.InterfaceDescription -match $pattern })
if ($usb.Count -eq 0) {
  Write-Host ''
  Write-Host '[X] No USB-tethering adapter found.'
  Write-Host '    1. Plug the phone in with a DATA cable (not a charge-only one).'
  Write-Host '    2. On the phone: Settings > Network > Hotspot and tethering > USB tethering = ON.'
  Write-Host '    3. Run this file again.'
  Write-Host ''
  Write-Host '    Adapters that are up right now:'
  Get-NetAdapter | Where-Object { $_.Status -eq 'Up' } | ForEach-Object {
    Write-Host ('      {0}  [{1}]' -f $_.Name, $_.InterfaceDescription)
  }
  return
}

foreach ($a in $usb) {
  Write-Host ''
  Write-Host ('[1/2] {0}  [{1}]' -f $a.Name, $a.InterfaceDescription)
  foreach ($family in 'IPv4', 'IPv6') {
    $if = Get-NetIPInterface -InterfaceIndex $a.ifIndex -AddressFamily $family -ErrorAction SilentlyContinue
    if ($null -eq $if) { continue }
    Set-NetIPInterface -InterfaceIndex $a.ifIndex -AddressFamily $family -InterfaceMetric $metric
    Write-Host ('      {0} metric: {1} -> {2}' -f $family, $if.InterfaceMetric, $metric)
  }
  $ip = Get-NetIPAddress -InterfaceIndex $a.ifIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Select-Object -First 1
  if ($ip) {
    Write-Host ('      this PC on the cable: {0}   <- the address the phone app connects to' -f $ip.IPAddress)
  }
}

Write-Host ''
Write-Host '[2/2] Firewall'
$rules = @(
  @{ Name = 'VR Century';     Protocol = 'TCP'; Port = 47810 },
  @{ Name = 'VR Century UDP'; Protocol = 'UDP'; Port = 47811 }
)
foreach ($r in $rules) {
  $have = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
  if ($have) {
    $have | Set-NetFirewallRule -Profile Any -Enabled True
    Write-Host ('      {0}: present, now applies to every profile' -f $r.Name)
  } else {
    New-NetFirewallRule -DisplayName $r.Name -Direction Inbound -Action Allow `
      -Protocol $r.Protocol -LocalPort $r.Port -Profile Any | Out-Null
    Write-Host ('      {0}: added ({1} {2}, every profile)' -f $r.Name, $r.Protocol, $r.Port)
  }
}

Write-Host ''
Write-Host 'Default routes now (lowest total wins - Wi-Fi should be on top):'
Get-NetRoute -DestinationPrefix '0.0.0.0/0' -ErrorAction SilentlyContinue |
  Sort-Object { $_.RouteMetric + $_.InterfaceMetric } | ForEach-Object {
    Write-Host ('      {0,-28} total metric {1}' -f $_.InterfaceAlias, ($_.RouteMetric + $_.InterfaceMetric))
  }
Write-Host ''
Write-Host 'Done. Start the server, then in the phone app press "Do tim may tinh"'
Write-Host 'and pick the entry marked "cap USB".'
