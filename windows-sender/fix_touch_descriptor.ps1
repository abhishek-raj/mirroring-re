<#
.SYNOPSIS
Fix the HUD's Bluetooth HID descriptor in Windows' SDP cache (Code 10).

.DESCRIPTION
The HUD's media-key collection declares 5 padding bits as Data instead of
Constant (81 02 instead of 81 03), so Windows rejects the whole descriptor:
"A non constant main item was declared without a corresponding usage."
HidBth reads the descriptor from the cached SDP record, so changing that one
byte in the cache makes the touch screen and media keys enumerate. Run from
an elevated PowerShell after pairing; re-run if the HUD is paired again.
Backups go to %LOCALAPPDATA%\mirroring-re; -Restore puts them back.

.EXAMPLE
.\fix_touch_descriptor.ps1 -Address 41:42:88:00:2D:A8
#>
param(
    [Parameter(Mandatory)][string]$Address,
    [switch]$Restore
)
$ErrorActionPreference = 'Stop'
$addr = ($Address -replace '[:\-]', '').ToLower()
if ($addr -notmatch '^[0-9a-f]{12}$') { throw "Address must be 12 hex digits, e.g. 41:42:88:00:2D:A8" }
$base = "HKLM:\SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices\$addr"
$backupDir = Join-Path $env:LOCALAPPDATA 'mirroring-re'
New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
# Media-key collection: 3 buttons, then 5 padding bits wrongly marked Data.
$bad = [byte[]](0x0A,0x23,0x02,0x15,0x00,0x25,0x01,0x75,0x01,0x95,0x03,0x81,0x02,0x95,0x05,0x81,0x02,0xC0)
$badHex = [BitConverter]::ToString($bad)
$fixedHex = $badHex.Substring(0, $badHex.Length - 5) + '03-C0'

foreach ($cache in 'CachedServices', 'DynamicCachedServices') {
    $key = "$base\$cache"
    if (-not (Test-Path -LiteralPath $key)) { "$cache not present"; continue }
    if ($Restore) {
        foreach ($file in Get-ChildItem -LiteralPath $backupDir -Filter "${addr}_${cache}_*.bin") {
            $record = $file.BaseName.Split('_')[-1]
            Set-ItemProperty -LiteralPath $key -Name $record -Type Binary -Value ([IO.File]::ReadAllBytes($file.FullName))
            "$cache\$record restored"
        }
        continue
    }
    $props = Get-ItemProperty -LiteralPath $key
    foreach ($record in $props.PSObject.Properties.Name | Where-Object { $_ -match '^[0-9a-fA-F]{8}$' }) {
        $value = [byte[]]$props.$record
        $hex = [BitConverter]::ToString($value)
        if ($hex.Contains($fixedHex)) { "$cache\$record already patched"; continue }
        $first = $hex.IndexOf($badHex)
        if ($first -lt 0) { continue }
        if ($hex.IndexOf($badHex, $first + 1) -ge 0) { throw "$cache\$record has the pattern more than once" }
        $backup = Join-Path $backupDir "${addr}_${cache}_$record.bin"
        if (-not (Test-Path -LiteralPath $backup)) { [IO.File]::WriteAllBytes($backup, $value) }
        $offset = $first / 3 + $bad.Length - 2
        $value[$offset] = 0x03
        Set-ItemProperty -LiteralPath $key -Name $record -Type Binary -Value $value
        "$cache\$record patched at byte $offset"
    }
}

$hid = Get-PnpDevice -PresentOnly | Where-Object {
    $_.InstanceId -like 'BTHENUM\{00001124-*' -and $_.InstanceId -like "*$($addr.ToUpper())*"
}
foreach ($dev in $hid) {
    pnputil /restart-device "$($dev.InstanceId)" | Out-Null
}
Start-Sleep -Seconds 3
$hid | ForEach-Object { Get-PnpDevice -InstanceId $_.InstanceId } | Format-Table Status, FriendlyName, InstanceId -AutoSize
