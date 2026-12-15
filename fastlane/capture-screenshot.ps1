<#
.SYNOPSIS
Captures one Play listing screenshot from a device or emulator over adb (#221).

.DESCRIPTION
Put the app on the screen named by -Screen first, in the state fastlane/SCREENSHOTS.md
describes. The script switches System UI to demo mode (fixed clock, full battery and signal,
no notification icons), captures the screen, writes it to
fastlane/metadata/android/en-US/images/phoneScreenshots/<name>.png, deletes any other file
holding that slot (the seeded .jpeg included), and leaves demo mode. Runs on Windows
PowerShell and on pwsh on Linux, so a CI job can reuse it.

.EXAMPLE
./fastlane/capture-screenshot.ps1 -Screen 2_main_recording
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('1_main_idle', '2_main_recording', '3_save_range')]
    [string]$Screen,
    [string]$Serial,
    [switch]$AllowAnyResolution
)

$ErrorActionPreference = 'Stop'
$ReferenceSize = '1080x1920'

function Invoke-Adb {
    $target = if ($Serial) { @('-s', $Serial) } else { @() }
    $output = & adb @target @args
    if ($LASTEXITCODE -ne 0) { throw "adb $($args -join ' ') failed with exit code $LASTEXITCODE" }
    $output
}

function Send-DemoCommand([string[]]$Extras) {
    Invoke-Adb shell am broadcast -a com.android.systemui.demo @Extras | Out-Null
}

$wmSize = (Invoke-Adb shell wm size) -join "`n"
$effective = ([regex]::Matches($wmSize, '\d+x\d+') | Select-Object -Last 1).Value
if ($effective -ne $ReferenceSize -and -not $AllowAnyResolution) {
    throw "The screen is $effective, the listing set is captured at $ReferenceSize (fastlane/SCREENSHOTS.md). Pass -AllowAnyResolution to capture anyway."
}

$folder = Join-Path $PSScriptRoot 'metadata/android/en-US/images/phoneScreenshots'
New-Item -ItemType Directory -Force -Path $folder | Out-Null
$slot = $Screen.Split('_')[0]
$destination = Join-Path $folder "$Screen.png"
$remote = '/sdcard/listing-screenshot.png'

$demoAllowed = ((Invoke-Adb shell settings get global sysui_demo_allowed) -join '').Trim()
try {
    Invoke-Adb shell settings put global sysui_demo_allowed 1 | Out-Null
    Send-DemoCommand @('-e', 'command', 'enter')
    Send-DemoCommand @('-e', 'command', 'clock', '-e', 'hhmm', '1200')
    Send-DemoCommand @('-e', 'command', 'battery', '-e', 'level', '100', '-e', 'plugged', 'false')
    Send-DemoCommand @('-e', 'command', 'network', '-e', 'wifi', 'show', '-e', 'level', '4')
    Send-DemoCommand @('-e', 'command', 'network', '-e', 'mobile', 'show', '-e', 'datatype', 'none', '-e', 'level', '4')
    Send-DemoCommand @('-e', 'command', 'notifications', '-e', 'visible', 'false')
    Start-Sleep -Seconds 1

    # screencap through a file and adb pull, not exec-out: a PowerShell pipe re-encodes
    # binary output and corrupts the PNG.
    Invoke-Adb shell screencap -p $remote | Out-Null
    $temporary = Join-Path ([IO.Path]::GetTempPath()) "$Screen.png"
    Invoke-Adb pull $remote $temporary | Out-Null
    Invoke-Adb shell rm $remote | Out-Null

    # A `wm size` override can pass the check above while screencap still returns the
    # physical size, so the captured file itself is what decides.
    [int[]]$header = [IO.File]::ReadAllBytes($temporary)[16..23]
    $width = ($header[0] -shl 24) -bor ($header[1] -shl 16) -bor ($header[2] -shl 8) -bor $header[3]
    $height = ($header[4] -shl 24) -bor ($header[5] -shl 16) -bor ($header[6] -shl 8) -bor $header[7]
    if ("${width}x${height}" -ne $ReferenceSize -and -not $AllowAnyResolution) {
        Remove-Item $temporary
        throw "The capture is ${width}x${height}, the listing set is captured at $ReferenceSize. Pass -AllowAnyResolution to keep it anyway."
    }

    Get-ChildItem $folder -File | Where-Object { $_.Name.Split('_')[0] -eq $slot } | Remove-Item
    Move-Item -Force $temporary $destination
    Write-Host "Wrote $destination"
}
finally {
    Send-DemoCommand @('-e', 'command', 'exit')
    $restore = if ($demoAllowed -eq '1') { '1' } else { '0' }
    Invoke-Adb shell settings put global sysui_demo_allowed $restore | Out-Null
}
