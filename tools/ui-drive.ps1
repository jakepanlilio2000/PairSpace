# UI driver for the reconstructed app on the running emulator.
# Usage: .\ui-drive.ps1 dump | texts | tap <text> | tapdesc <desc> | type <text> | key <event> | shot <name> | sleep <s>
param(
    [Parameter(Position = 0)][string]$Action = 'dump',
    [Parameter(Position = 1, ValueFromRemainingArguments = $true)][string[]]$Args
)

$ErrorActionPreference = 'Stop'
$adb = 'C:\Users\ADMINISTRATOR\AppData\Local\Android\Sdk\platform-tools\adb.exe'
$serial = 'emulator-5554'
$root = Split-Path $PSScriptRoot -Parent
$outDir = Join-Path $root 'work\runtime'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Invoke-Adb {
    & $adb -s $serial @args 2>&1
}

function Get-Ui {
    Invoke-Adb shell uiautomator dump /sdcard/ui.xml | Out-Null
    $tmp = Join-Path $env:TEMP 'ui.xml'
    Invoke-Adb pull /sdcard/ui.xml $tmp | Out-Null
    return [xml](Get-Content $tmp -Raw)
}

function Get-Center([string]$bounds) {
    if ($bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
        return @((([int]$matches[1] + [int]$matches[3]) / 2), (([int]$matches[2] + [int]$matches[4]) / 2))
    }
    return $null
}

function Enter-Text([string]$text) {
    # adb input text escapes: spaces as %s, and shell-special characters avoided in callers.
    $escaped = $text.Replace(' ', '%s')
    Invoke-Adb shell input text $escaped | Out-Null
}

switch ($Action) {
    'dump' {
        $ui = Get-Ui
        $ui.SelectNodes('//node') | Where-Object { $_.text -or $_.hint } |
            ForEach-Object { "{0,-24} | hint={1,-24} | {2} | {3}" -f $_.text, $_.hint, $_.class, $_.bounds }
    }
    'texts' {
        $ui = Get-Ui
        $ui.SelectNodes('//node[@text!=""]') | ForEach-Object { $_.text }
    }
    'tap' {
        $ui = Get-Ui
        $wanted = ($Args -join ' ').ToLower()
        $candidates = @($ui.SelectNodes('//node[@text!=""]') | Where-Object { $_.text.ToLower() -eq $wanted })
        if ($candidates.Count -eq 0) {
            $candidates = @($ui.SelectNodes('//node[@text!=""]') | Where-Object { $_.text.ToLower().Contains($wanted) })
        }
        if ($candidates.Count -eq 0) { Write-Error "no node with text '$($Args -join ' ')'" }
        # Prefer a node whose point falls inside a clickable container (rows wrap their labels).
        $clickable = @($ui.SelectNodes('//node[@clickable="true"]'))
        $chosen = $null
        foreach ($cand in $candidates) {
            $c = Get-Center $cand.bounds
            foreach ($cl in $clickable) {
                if ($cl.bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
                    $l = [int]$matches[1]; $t = [int]$matches[2]; $r = [int]$matches[3]; $b = [int]$matches[4]
                    if ($c[0] -ge $l -and $c[0] -le $r -and $c[1] -ge $t -and $c[1] -le $b) {
                        $chosen = $cand
                        break
                    }
                }
            }
            if ($chosen) { break }
        }
        if (-not $chosen) { $chosen = $candidates[-1] }
        $c = Get-Center $chosen.bounds
        Invoke-Adb shell input tap ([int]$c[0]) ([int]$c[1]) | Out-Null
        "tapped '$($chosen.text)' at $([int]$c[0]),$([int]$c[1])"
    }
    'tapdesc' {
        $ui = Get-Ui
        $node = $ui.SelectSingleNode("//node[@content-desc='$($Args -join ' ')']")
        if (-not $node) { Write-Error "no node with content-desc '$($Args -join ' ')'" }
        $c = Get-Center $node.bounds
        Invoke-Adb shell input tap ([int]$c[0]) ([int]$c[1]) | Out-Null
        "tapped desc '$($Args -join ' ')'"
    }
    'tapxy' {
        Invoke-Adb shell input tap ([int]$Args[0]) ([int]$Args[1]) | Out-Null
        "tapped $($Args[0]),$($Args[1])"
    }
    'focus-type' {
        # focus a field by hint text, then type into it
        $ui = Get-Ui
        $hint = $Args[0]
        $value = $Args[1]
        $node = $ui.SelectSingleNode("//node[@hint='$hint']")
        if (-not $node) { Write-Error "no field with hint '$hint'" }
        $c = Get-Center $node.bounds
        Invoke-Adb shell input tap ([int]$c[0]) ([int]$c[1]) | Out-Null
        Start-Sleep -Milliseconds 350
        Enter-Text $value
        "typed into '$hint'"
    }
    'type' {
        Enter-Text ($Args -join ' ')
        "typed"
    }
    'key' {
        Invoke-Adb shell input keyevent $Args[0] | Out-Null
        "key $($Args[0])"
    }
    'back' {
        Invoke-Adb shell input keyevent 4 | Out-Null
        'back'
    }
    'shot' {
        $name = if ($Args.Count -gt 0) { $Args[0] } else { 'shot' }
        Invoke-Adb shell screencap -p /sdcard/shot.png | Out-Null
        $dest = Join-Path $outDir "$name.png"
        Invoke-Adb pull /sdcard/shot.png $dest | Out-Null
        "saved $dest"
    }
    'sleep' {
        Start-Sleep -Seconds ([double]$Args[0])
        "slept $($Args[0])"
    }
    'crashes' {
        $log = & $adb -s $serial logcat -d -b crash 2>&1
        if ($log) { $log | Select-Object -Last 40 } else { 'no crash buffer entries' }
    }
    'errors' {
        & $adb -s $serial logcat -d 2>&1 | Select-String -Pattern 'AndroidRuntime|FATAL EXCEPTION|E PairSpace|Exception' |
            Select-Object -Last 30 | ForEach-Object { $_.Line }
    }
    default { Write-Error "unknown action: $Action" }
}

