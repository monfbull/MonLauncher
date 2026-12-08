<#
.SYNOPSIS
Measures MonLauncher's memory, frame timing and start-up times on a TV or emulator over adb.

.DESCRIPTION
Runs the same scenario every time, so results can be compared between builds:
  1. Cold start (x5): another app in front, force-stop MonLauncher, start it.
  2. Memory right after start.
  3. Frame timing: dock left/right, open the grid, scroll down and up, close it. Twice.
  4. Memory after scrolling the grid.
  5. Wallpaper switches: cycles through the library twice and ends on the original.
  6. Memory after the wallpaper switches.
  7. Icon pack switches: back and forth three times, ends on the original.
  8. Memory after the icon pack switches.
  9. Home press (x5): Android settings in front, then Home.
 10. Memory in the background: Android settings in front for 30 s.

Arrow keys during timing are never followed by OK. Every OK checks the focused item first and stops the
run if it isn't the expected one, so it can't open an app by mistake. The user's wallpaper and icon pack
are put back at the end of each phase.

.EXAMPLE
./Measure.ps1 -Serial <device-ip>:5555 -Label baseline-0.1.0-beta.3 -Runs 3
#>
param(
    [string]$Serial,
    [Parameter(Mandatory)][string]$Label,
    [int]$Runs = 3,
    [string]$OutDir = (Join-Path $PSScriptRoot '..\..\docs\perf'),
    # Quick leak check instead of the full scenario: fresh start, then memory after every 2 cycles of
    # wallpaper switches. Memory that keeps climbing between readings means something is still held.
    [int]$WallpaperLeakCheck = 0,
    # Quick frame-timing check instead of the full scenario: the dock + grid sequence, this many times.
    [int]$FramesOnly = 0,
    # Compiles the app (cmd package compile -m speed) before measuring. A fresh install isn't compiled yet
    # and runs slower until Android does it in the background, so use this when comparing builds
    # installed at different times. Android 14 compiles to speed-profile even when asked for speed: the
    # state each result records ("compiled") is what was measured.
    [switch]$CompileFirst,
    # With -FramesOnly: before each round, open Android settings and come back, as after using an app.
    # Hiding the launcher frees the grid pictures, so this measures opening the grid after a return.
    [switch]$ReturnFromApp
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'TvUi.psm1') -Force
if ($Serial) { Set-TvSerial $Serial }

$Launcher = 'mon.launcher'
$Activity = 'mon.launcher/.MainActivity'

function Write-Step([string]$Text) { Write-Host "[$(Get-Date -Format HH:mm:ss)] $Text" }

function Get-SystemDmabufKb {
    $line = @(Invoke-TvShell 'dumpsys meminfo | grep DMA-BUF:')[0]
    if ("$line" -match 'DMA-BUF:\s+([\d,]+)K') { [int]($Matches[1] -replace ',', '') } else { $null }
}

function Get-Memory {
    # Ask by pid: on some devices (seen on an Android 11 emulator) asking by name prints only the
    # system-wide summary.
    $procId = ((Invoke-TvShell "pidof $Launcher") -join ' ').Trim().Split(' ')[0]
    if (-not $procId) { return [ordered]@{ alive = $false } }
    $out = Invoke-TvShell "dumpsys meminfo $procId"
    $text = $out -join "`n"
    if ($text -match 'No process found') { return [ordered]@{ alive = $false } }
    $get = { param($name) if ($text -match "(?m)^\s*${name}:\s+(\d+)") { [int]$Matches[1] } else { $null } }
    [ordered]@{
        alive = $true
        totalPssKb = & $get 'TOTAL PSS'
        javaHeapKb = & $get 'Java Heap'
        nativeHeapKb = & $get 'Native Heap'
        graphicsKb = & $get 'Graphics'
        totalRssKb = if ($text -match 'TOTAL RSS:\s+(\d+)') { [int]$Matches[1] } else { $null }
        # GPU-only (hardware) bitmaps live in DMA-BUF memory, which an app's PSS doesn't include and which
        # can't be read per app without root. This is the whole device's total; compare it between builds
        # at the same point of the scenario.
        systemDmabufKb = Get-SystemDmabufKb
    }
}

function Get-Frames {
    $text = (Invoke-TvShell "dumpsys gfxinfo $Launcher") -join "`n"
    $num = { param($pattern) if ($text -match $pattern) { [double]$Matches[1] } else { $null } }
    [ordered]@{
        frames = & $num 'Total frames rendered: (\d+)'
        jankyPercent = & $num 'Janky frames: \d+ \(([\d.]+)%\)'
        p50Ms = & $num '(?m)^50th percentile: (\d+)ms'
        p90Ms = & $num '(?m)^90th percentile: (\d+)ms'
        p95Ms = & $num '(?m)^95th percentile: (\d+)ms'
        p99Ms = & $num '(?m)^99th percentile: (\d+)ms'
        gpuP50Ms = & $num '50th gpu percentile: (\d+)ms'
        slowUiThread = & $num 'Number Slow UI thread: (\d+)'
        slowBitmapUploads = & $num 'Number Slow bitmap uploads: (\d+)'
    }
}

function Get-StartTime([string]$StartArgs) {
    $out = (Invoke-TvShell "am start -W $StartArgs") -join "`n"
    [ordered]@{
        totalMs = if ($out -match 'TotalTime: (\d+)') { [int]$Matches[1] } else { $null }
        state = if ($out -match 'LaunchState: (\w+)') { $Matches[1] } else { $null }
    }
}

function Open-AndroidSettings {
    Invoke-TvShell 'am start -W -a android.settings.SETTINGS' | Out-Null
    Start-Sleep -Seconds 1
}

function Test-HomeIsLauncher {
    ((Invoke-TvShell 'pm resolve-activity -a android.intent.action.MAIN -c android.intent.category.HOME') -join "`n") -match 'name=mon\.launcher\.MainActivity'
}

# The home screen with a dock tile focused: every focusable item is in the dock row at the bottom,
# except the settings button at the top. The grid and panels add focusable items elsewhere.
# Returns 'dock' (home, dock tile focused), 'button' (home, settings button focused) or 'other'.
function Get-HomeState($Ui) {
    $top = { param($n) if ($n.bounds -match '^\[\d+,(\d+)\]') { [int]$Matches[1] } else { -1 } }
    # Fractions of the screen height, so it works at 720p and 1080p.
    $screenHeight = if ($Ui.SelectSingleNode('//node').bounds -match '\]\[\d+,(\d+)\]$') { [int]$Matches[1] } else { 1080 }
    $highLine = $screenHeight * 0.28
    $lowLine = $screenHeight * 0.65
    $nodes = @($Ui.SelectNodes("//node[@focusable='true']"))
    $high = @($nodes | Where-Object { (& $top $_) -lt $highLine })
    $low = @($nodes | Where-Object { (& $top $_) -gt $lowLine })
    $focused = $Ui.SelectSingleNode("//node[@focused='true']")
    $isHome = $low.Count -gt 0 -and $high.Count -eq 1 -and ($high.Count + $low.Count) -eq $nodes.Count -and
        $focused -and (Get-TopActivity) -like "$Launcher/*"
    if (-not $isHome) { 'other' } elseif ((& $top $focused) -gt $lowLine) { 'dock' } else { 'button' }
}

# Gets back to the home screen with a dock tile focused.
function Reset-ToHome {
    if ((Get-TopActivity) -notlike "$Launcher/*") {
        Invoke-TvShell 'am start -W -a android.intent.action.MAIN -c android.intent.category.HOME' | Out-Null
        Start-Sleep -Seconds 1
    }
    for ($i = 0; $i -lt 4; $i++) {
        switch (Get-HomeState (Get-TvUi)) {
            'dock' { return }
            'button' { Send-TvKey Down -DelayMs 700 }   # Down from the settings button returns to the dock
            default { Send-TvKey Back -DelayMs 900 }
        }
    }
    throw "Couldn't get back to the home screen (focused: '$((Get-FocusedLabels) -join ' | ')')."
}

function Invoke-ColdStarts([int]$Count) {
    $results = @()
    for ($i = 0; $i -lt $Count; $i++) {
        Open-AndroidSettings
        Invoke-TvShell "am force-stop $Launcher" | Out-Null
        Start-Sleep -Seconds 1
        $results += Get-StartTime "-n $Activity"
        Start-Sleep -Seconds 2
    }
    , $results
}

function Invoke-HomePresses([int]$Count) {
    $results = @()
    for ($i = 0; $i -lt $Count; $i++) {
        Open-AndroidSettings
        $results += Get-StartTime '-a android.intent.action.MAIN -c android.intent.category.HOME'
        Start-Sleep -Seconds 1
    }
    , $results
}

function Invoke-FrameScenario {
    Reset-ToHome
    Invoke-TvShell "dumpsys gfxinfo $Launcher reset" | Out-Null
    for ($round = 0; $round -lt 2; $round++) {
        if ($ReturnFromApp) {
            Invoke-TvShell 'am start -W -a android.settings.SETTINGS' | Out-Null
            Start-Sleep -Seconds 2
            Reset-ToHome
        }
        Send-TvKey Right -Times 4 -DelayMs 400
        Send-TvKey Left -Times 4 -DelayMs 400
        Send-TvKey Down -DelayMs 1200       # opens the grid
        Send-TvKey Down -Times 5 -DelayMs 400
        Send-TvKey Up -Times 5 -DelayMs 400
        Send-TvKey Back -DelayMs 1200       # closes the grid
    }
    Start-Sleep -Seconds 1
    $frames = Get-Frames
    Reset-ToHome
    $frames
}

function Open-LauncherSettings {
    Reset-ToHome
    Select-Item 'Settings' Up -Steps 1 -WaitMs 1000
}

# Settings panel rows, top to bottom. Focus starts on the first one.
$SettingsRows = @('Android settings', 'Sound effects', 'Volume', 'Wallpaper', 'Icon pack', 'About & diagnostics')

function Invoke-WallpaperSwitches([int]$Cycles = 2) {
    Open-LauncherSettings
    Select-Item 'Wallpaper' Down -Steps ([array]::IndexOf($SettingsRows, 'Wallpaper')) -WaitMs 1500

    # Focus starts on the current wallpaper once the list has loaded. The others are the library
    # thumbnails in the same row.
    for ($i = 0; $i -lt 5; $i++) {
        $ui = Get-TvUi
        $focusedNode = $ui.SelectSingleNode("//node[@focused='true']")
        $original = if ($focusedNode) { @(Get-NodeLabels $focusedNode)[0] } else { '' }
        if ($original -match '\.(jpe?g|png|webp)$') { break }
        Start-Sleep -Milliseconds 500
    }
    if ($original -notmatch '\.(jpe?g|png|webp)$') { throw "Expected a wallpaper to be focused, found '$original'." }
    $rowTop = if ($focusedNode.bounds -match '^\[\d+,(\d+)\]') { [int]$Matches[1] } else { throw 'No bounds' }
    $thumbs = @($ui.SelectNodes("//node[@focusable='true']") | ForEach-Object {
            $name = @(Get-NodeLabels $_)[0]
            if ($name -match '\.(jpe?g|png|webp)$' -and $_.bounds -match '^\[(\d+),(\d+)\]' -and [math]::Abs([int]$Matches[2] - $rowTop) -lt 40) {
                [pscustomobject]@{ Name = $name; X = [int]$Matches[1] }
            }
        } | Sort-Object X)
    if ($thumbs.Count -lt 2) {
        # A fresh install has only the bundled wallpaper.
        Write-Step '  skipped: fewer than two wallpapers in the library'
        Send-TvKey Back -DelayMs 900; Send-TvKey Back -DelayMs 900; Reset-ToHome
        return [ordered]@{ switches = 0; wallpapers = $thumbs.Count; skipped = $true }
    }
    $names = @($thumbs | ForEach-Object { $_.Name })

    $order = @($names | Where-Object { $_ -ne $original }) + @($original)
    $switches = 0
    $at = [array]::IndexOf($names, $original)
    for ($c = 0; $c -lt $Cycles; $c++) {
        foreach ($name in $order) {
            $to = [array]::IndexOf($names, $name)
            Select-Item $name $(if ($to -lt $at) { 'Left' } else { 'Right' }) -Steps ([math]::Abs($to - $at)) -WaitMs 1500
            $at = $to
            $switches++
        }
    }
    Send-TvKey Back -DelayMs 900
    Send-TvKey Back -DelayMs 900
    Reset-ToHome
    [ordered]@{ switches = $switches; wallpapers = $thumbs.Count; endedOn = 'original' }
}

function Invoke-IconPackSwitches([int]$Pairs = 3) {
    Open-LauncherSettings
    Select-Item 'Icon pack' Down -Steps ([array]::IndexOf($SettingsRows, 'Icon pack')) -WaitMs 1200
    $ui = Get-TvUi
    $original = "$(@(Get-FocusedLabels $ui)[0])"
    $choices = @($ui.SelectNodes("//node[@focusable='true']") | ForEach-Object { "$(@(Get-NodeLabels $_)[0])" })
    $other = $choices | Where-Object { $_ -ne $original } | Select-Object -First 1
    if (-not $other) {
        # No icon pack installed: "App icons" is the only choice.
        Write-Step '  skipped: no icon pack installed'
        Send-TvKey Back -DelayMs 900; Send-TvKey Back -DelayMs 900; Reset-ToHome
        return [ordered]@{ switches = 0; choices = $choices.Count; skipped = $true }
    }
    $gap = [array]::IndexOf($choices, $other) - [array]::IndexOf($choices, $original)
    $toOther = if ($gap -lt 0) { 'Up' } else { 'Down' }
    $toOriginal = if ($toOther -eq 'Up') { 'Down' } else { 'Up' }
    for ($p = 0; $p -lt $Pairs; $p++) {
        Select-Item $other $toOther -Steps ([math]::Abs($gap)) -WaitMs 2000          # tiles reload with the new art
        Select-Item $original $toOriginal -Steps ([math]::Abs($gap)) -WaitMs 2000
    }
    Send-TvKey Back -DelayMs 900
    Send-TvKey Back -DelayMs 900
    Reset-ToHome
    [ordered]@{ switches = $Pairs * 2; choices = $choices.Count; endedOn = 'original' }
}

function Invoke-Background {
    Open-AndroidSettings
    Start-Sleep -Seconds 30
    $mem = Get-Memory
    Invoke-TvShell 'am start -W -a android.intent.action.MAIN -c android.intent.category.HOME' | Out-Null
    Start-Sleep -Seconds 2
    $mem
}

# --- Run ---
if ((Invoke-TvShell "pm path $Launcher") -notmatch 'package:') { throw "$Launcher isn't installed." }
if (-not (Test-HomeIsLauncher)) { throw 'MonLauncher is not the Home app on this device; set it before measuring.' }
$pkg = (Invoke-TvShell "dumpsys package $Launcher") -join "`n"
$device = [ordered]@{
    model = ((Invoke-TvShell 'getprop ro.product.model') -join '').Trim()
    sdk = ((Invoke-TvShell 'getprop ro.build.version.sdk') -join '').Trim()
    memTotalKb = if (((Invoke-TvShell 'cat /proc/meminfo') -join "`n") -match 'MemTotal:\s+(\d+)') { [int]$Matches[1] } else { $null }
    screen = ((Invoke-TvShell 'wm size') -join '; ').Trim()
    animationScale = ((Invoke-TvShell 'settings get global animator_duration_scale') -join '').Trim()
}
$build = [ordered]@{
    versionName = if ($pkg -match 'versionName=(\S+)') { $Matches[1] } else { $null }
    versionCode = if ($pkg -match 'versionCode=(\d+)') { [int]$Matches[1] } else { $null }
    debuggable = $pkg -match 'flags=\[[^\]]*DEBUGGABLE'
}
if ($build.debuggable) { Write-Warning 'This is a debuggable build; frame timings will be far slower than a release build.' }

if ($CompileFirst) {
    Write-Step "Compiling $Launcher (speed)"
    Invoke-TvShell "cmd package compile -m speed -f $Launcher" | Out-Null
    Invoke-TvShell 'am start -W -a android.intent.action.MAIN -c android.intent.category.HOME' | Out-Null
    Start-Sleep -Seconds 5
}
$build.compiled = if (((Invoke-TvShell 'dumpsys package dexopt') -join "`n") -match "(?s)\[$([regex]::Escape($Launcher))\].*?\[status=([\w-]+)\]") { $Matches[1] } else { $null }

if ($FramesOnly -gt 0) {
    $frames = @()
    for ($i = 1; $i -le $FramesOnly; $i++) {
        $f = Invoke-FrameScenario
        Write-Step "  frames run ${i}: $($f.jankyPercent)% janky, p50 $($f.p50Ms) ms, p90 $($f.p90Ms) ms, p99 $($f.p99Ms) ms"
        $frames += $f
    }
    New-Item -ItemType Directory -Force $OutDir | Out-Null
    [ordered]@{ label = $Label; date = (Get-Date).ToString('s'); device = $device; build = $build; frames = $frames } |
        ConvertTo-Json -Depth 8 | Out-File -Encoding utf8 (Join-Path $OutDir "$Label.json")
    return
}

if ($WallpaperLeakCheck -gt 0) {
    Write-Step 'Wallpaper leak check: cold start'
    Invoke-ColdStarts 1 | Out-Null
    Start-Sleep -Seconds 10
    Reset-ToHome
    $readings = @([ordered]@{ switches = 0; memory = Get-Memory })
    $total = 0
    for ($i = 1; $i -le $WallpaperLeakCheck; $i++) {
        $w = Invoke-WallpaperSwitches
        $total += $w.switches
        Start-Sleep -Seconds 3
        $readings += [ordered]@{ switches = $total; memory = Get-Memory }
        Write-Step "  after $total switches: PSS $([int]($readings[-1].memory.totalPssKb / 1024)) MB, native $([int]($readings[-1].memory.nativeHeapKb / 1024)) MB, graphics $([int]($readings[-1].memory.graphicsKb / 1024)) MB"
    }
    New-Item -ItemType Directory -Force $OutDir | Out-Null
    [ordered]@{ label = $Label; date = (Get-Date).ToString('s'); device = $device; build = $build; wallpaperLeakCheck = $readings } |
        ConvertTo-Json -Depth 8 | Out-File -Encoding utf8 (Join-Path $OutDir "$Label.json")
    return
}

$all = @()
for ($run = 1; $run -le $Runs; $run++) {
    Write-Step "Run $run of $Runs"
    $r = [ordered]@{ run = $run; started = (Get-Date).ToString('s') }
    Write-Step '  cold starts'
    $r.coldStarts = Invoke-ColdStarts 5
    Start-Sleep -Seconds 10
    Reset-ToHome
    $r.memoryFresh = Get-Memory
    Write-Step '  frame timing'
    $r.frames = Invoke-FrameScenario
    $r.memoryAfterGrid = Get-Memory
    Write-Step '  wallpaper switches'
    $r.wallpaper = Invoke-WallpaperSwitches
    Start-Sleep -Seconds 3
    $r.memoryAfterWallpapers = Get-Memory
    Write-Step '  icon pack switches'
    $r.iconPack = Invoke-IconPackSwitches
    Start-Sleep -Seconds 3
    $r.memoryAfterIconPacks = Get-Memory
    Write-Step '  home presses'
    $r.homePresses = Invoke-HomePresses 5
    Write-Step '  background'
    $r.memoryBackground = Invoke-Background
    Reset-ToHome
    if (-not (Test-HomeIsLauncher)) { throw 'Home is no longer MonLauncher after the run.' }
    $all += $r
}

# --- Save ---
New-Item -ItemType Directory -Force $OutDir | Out-Null
$result = [ordered]@{ label = $Label; date = (Get-Date).ToString('s'); device = $device; build = $build; runs = $all }
$jsonPath = Join-Path $OutDir "$Label.json"
$result | ConvertTo-Json -Depth 8 | Out-File -Encoding utf8 $jsonPath
& (Join-Path $PSScriptRoot 'Report.ps1') -Json $jsonPath -Label $Label -OutPath (Join-Path $OutDir "$Label.md")
Write-Step "Wrote $jsonPath"
