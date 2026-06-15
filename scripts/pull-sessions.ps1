#Requires -Version 5.1
<#
.SYNOPSIS
  HS156 Util の撮影セッションを Android 端末から吸い出す。

.DESCRIPTION
  端末上の Pictures/yyyy-MM-dd/NNN/ (写真 + session.log) を、
  セッション構造を保ったまま手元へ pull する。

.PARAMETER DestDir
  吸い出し先ディレクトリ (省略時: リポジトリの tmp\)。

.EXAMPLE
  scripts\pull-sessions.ps1
  scripts\pull-sessions.ps1 C:\Users\me\hs156-data
  $env:ADB = "C:\path\to\adb.exe"; scripts\pull-sessions.ps1
#>
param(
    [string]$DestDir = ""
)

$ErrorActionPreference = 'Stop'

$PKG    = "net.yuiseki.hs156util"
$REMOTE = "/sdcard/Android/data/$PKG/files/Pictures"

# --- adb を探す (ADB 環境変数 > PATH > 既定 SDK パス) ---
$adb = $env:ADB
if (-not $adb) {
    if (Get-Command adb -ErrorAction SilentlyContinue) {
        $adb = "adb"
    } elseif ($env:ANDROID_HOME -and (Test-Path "$env:ANDROID_HOME\platform-tools\adb.exe")) {
        $adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
    } elseif (Test-Path "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe") {
        $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
    } else {
        Write-Error "adb が見つかりません。ANDROID_HOME か PATH を設定するか `$env:ADB で指定してください"
        exit 1
    }
}

# --- 吸い出し先 ---
$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $DestDir) { $DestDir = Join-Path $repoRoot "tmp" }
New-Item -ItemType Directory -Force -Path $DestDir | Out-Null

# --- 端末接続チェック ---
& $adb get-state 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Error "端末が接続されていません (``$adb devices`` で確認)"
    exit 1
}

$deviceLine = (& $adb devices -l) | Select-Object -Skip 1 | Where-Object { $_ -match '\S' } | Select-Object -First 1
Write-Host "device : $deviceLine"
Write-Host "remote : $REMOTE"
Write-Host "dest   : $DestDir"
Write-Host ""

# --- 日付ディレクトリを走査 ---
$lsRaw = & $adb shell "ls -1 $REMOTE" 2>&1
$dates  = $lsRaw | ForEach-Object { $_ -replace "`r" } | Where-Object { $_ -match '^\d{4}-\d{2}-\d{2}$' }

if (-not $dates) {
    Write-Host "セッションディレクトリ (yyyy-MM-dd/NNN) が見つかりません。"
    exit 0
}

$totalPhotos   = 0
$totalSessions = 0

foreach ($d in $dates) {
    $sessRaw  = & $adb shell "ls -1 $REMOTE/$d" 2>&1
    $sessions = $sessRaw | ForEach-Object { $_ -replace "`r" } | Where-Object { $_ -match '^\d{3}$' }
    foreach ($s in $sessions) {
        $out = Join-Path $DestDir "$d\$s"
        New-Item -ItemType Directory -Force -Path $out | Out-Null

        # -a (mtime 保持) を試みて失敗したら通常 pull
        & $adb pull -a "$REMOTE/$d/$s/." $out 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) {
            & $adb pull "$REMOTE/$d/$s/." $out | Out-Null
        }

        $cnt = (Get-ChildItem -Path $out -Filter "*.jpg" -File -ErrorAction SilentlyContinue).Count
        $log = if (Test-Path (Join-Path $out "session.log")) { "yes" } else { "no" }
        Write-Host ("  {0}/{1} : {2,3} 枚 (session.log={3})" -f $d, $s, $cnt, $log)
        $totalPhotos   += $cnt
        $totalSessions += 1
    }
}

Write-Host ""
Write-Host "完了: $totalSessions セッション / $totalPhotos 枚 -> $DestDir"
