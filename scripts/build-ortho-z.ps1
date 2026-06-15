#Requires -Version 5.1
<#
.SYNOPSIS
  HS156 セッションのオルソをメモリの大きいリモート Linux ホスト上で構築する。

.DESCRIPTION
  SSH 接続が途中で切れても困らないよう、ODM はリモートでデタッチ実行し、
  run / status / fetch / kill のサブコマンドに分ける。

.PARAMETER Command
  run | status | fetch | kill

.PARAMETER SessionDir
  (run のみ) セッションディレクトリ (例: tmp\2026-06-15\001)

.PARAMETER ProjectName
  ODM プロジェクト名 (省略時: yyyy-MM-dd_NNN)

.EXAMPLE
  $env:ZHOST="my-server"; scripts\build-ortho-z.ps1 run tmp\2026-06-15\001
  $env:ZHOST="my-server"; scripts\build-ortho-z.ps1 status 2026-06-15_001
  $env:ZHOST="my-server"; scripts\build-ortho-z.ps1 fetch  2026-06-15_001
  $env:ZHOST="my-server"; scripts\build-ortho-z.ps1 kill   2026-06-15_001

.NOTES
  環境変数 (.env またはシェル):
    ZHOST             SSH 先 (~/.ssh/config のホスト名。既定 odm-remote)
    ZODM              リモートの ODM datasets ルート (既定 ~/hs156-odm)
    FULL3D=1 / FAST=1 モード切替
    IGNORE_GSD / AUTO_BOUNDARY / PC_FILTER / MIN_FEATURES / GPS_ACCURACY / ODM_ARGS

  ファイル転送: WSL の rsync が使えれば rsync -az、なければ scp -r にフォールバック。
#>
param(
    [Parameter(Mandatory)][ValidateSet("run","status","fetch","kill")][string]$Command,
    [string]$SessionDir   = "",
    [string]$ProjectName  = ""
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot

# --- .env 読み込み (既に環境にある変数は上書きしない) ---
$envFile = Join-Path $repoRoot ".env"
if (Test-Path $envFile) {
    Get-Content $envFile | ForEach-Object {
        $line = $_.Trim()
        if ($line -match '^#' -or $line -eq '') { return }
        $idx = $line.IndexOf('=')
        if ($idx -lt 1) { return }
        $key = $line.Substring(0, $idx).Trim()
        $val = $line.Substring($idx + 1).Trim().Trim('"').Trim("'")
        if ($key -and -not [System.Environment]::GetEnvironmentVariable($key)) {
            [System.Environment]::SetEnvironmentVariable($key, $val, "Process")
        }
    }
}

$ZHOST = if ($env:ZHOST) { $env:ZHOST } else { "odm-remote" }
$ZODM  = if ($env:ZODM)  { $env:ZODM }  else { "~/hs156-odm" }

function Invoke-SSH {
    param([string[]]$Args)
    & ssh -o ConnectTimeout=25 -o ServerAliveInterval=10 $ZHOST @Args
}

function Get-ContainerName([string]$project) {
    "odm_" + ($project -replace '[^A-Za-z0-9_]', '_')
}

function Build-PipelineArgs {
    $mf   = if ($env:MIN_FEATURES) { $env:MIN_FEATURES } else { "16000" }
    $ga   = if ($env:GPS_ACCURACY) { $env:GPS_ACCURACY } else { "3" }
    $pcf  = if ($env:PC_FILTER)    { $env:PC_FILTER }    else { "2" }
    $extra = if ($env:ODM_ARGS)    { $env:ODM_ARGS }     else { "" }

    if ($env:FULL3D -eq "1") {
        $args = "--orthophoto-resolution 1 --pc-quality high --feature-quality ultra --gps-accuracy $ga --min-num-features $mf"
    } elseif ($env:FAST -eq "1") {
        $args = "--fast-orthophoto --min-num-features $mf"
    } else {
        $args = "--skip-3dmodel --pc-quality high --feature-quality ultra --orthophoto-resolution 1 --gps-accuracy $ga --min-num-features $mf"
    }
    if ($env:IGNORE_GSD -eq "1")    { $args += " --ignore-gsd" }
    if ($env:AUTO_BOUNDARY -ne "0") { $args += " --auto-boundary" }
    $args += " --pc-filter $pcf"
    if ($extra) { $args += " $extra" }
    return $args
}

# --- rsync/scp 判定 ---
function Invoke-Transfer([string]$localDir, [string]$remoteTarget) {
    # WSL の rsync を優先
    $hasWsl = Get-Command wsl -ErrorAction SilentlyContinue
    if ($hasWsl) {
        $wslSrc = wsl wslpath -a $localDir
        if ($LASTEXITCODE -eq 0 -and $wslSrc) {
            wsl rsync -az -e "ssh -o ConnectTimeout=25" "${wslSrc}/" "${remoteTarget}/"
            if ($LASTEXITCODE -eq 0) { return }
        }
    }
    # scp フォールバック
    Write-Warning "WSL rsync が使えないため scp で転送します"
    scp -r -o ConnectTimeout=25 "$localDir\*" "${remoteTarget}/"
}

function Invoke-Fetch([string]$remoteDir, [string]$localDir) {
    New-Item -ItemType Directory -Force -Path $localDir | Out-Null
    $hasWsl = Get-Command wsl -ErrorAction SilentlyContinue
    if ($hasWsl) {
        $wslDst = wsl wslpath -a $localDir
        if ($LASTEXITCODE -eq 0 -and $wslDst) {
            wsl rsync -az -e "ssh -o ConnectTimeout=25" "${remoteDir}/" "${wslDst}/"
            if ($LASTEXITCODE -eq 0) { return }
        }
    }
    Write-Warning "WSL rsync が使えないため scp で転送します"
    scp -r -o ConnectTimeout=25 "${remoteDir}/*" $localDir
}

switch ($Command) {
    "run" {
        if (-not $SessionDir -or -not (Test-Path $SessionDir -PathType Container)) {
            Write-Error "SESSION_DIR を指定してください (例: tmp\2026-06-15\001)"
            exit 1
        }
        $SRC = (Resolve-Path $SessionDir).Path
        if (-not $ProjectName) {
            $ProjectName = "$(Split-Path -Leaf (Split-Path -Parent $SRC))_$(Split-Path -Leaf $SRC)"
        }
        $NAME = Get-ContainerName $ProjectName

        # 1) GPS タグ付きを選別してローカル staging へ
        $stage = New-Item -ItemType Directory -Force -Path (Join-Path $env:TEMP "hs156_stage_$(Get-Random)")
        if ($env:INCLUDE_NOFIX -eq "1") {
            Copy-Item "$SRC\*.jpg" $stage.FullName
        } elseif (Get-Command python3 -ErrorAction SilentlyContinue) {
            $pyScript = @"
import sys, glob, os, shutil
try:
    from PIL import Image
    src, dst = sys.argv[1], sys.argv[2]
    n = 0
    for f in sorted(glob.glob(os.path.join(src, "*.jpg"))):
        try:
            gi = (Image.open(f)._getexif() or {}).get(34853, {})
            if 1 in gi and 2 in gi:
                shutil.copy2(f, os.path.join(dst, os.path.basename(f))); n += 1
        except Exception: pass
    print(f"選別: GPS タグ付き {n} 枚")
except ImportError:
    import shutil
    for f in sorted(glob.glob(os.path.join(sys.argv[1], "*.jpg"))):
        shutil.copy2(f, os.path.join(sys.argv[2], os.path.basename(f)))
"@
            python3 -c $pyScript $SRC $stage.FullName
        } else {
            Copy-Item "$SRC\*.jpg" $stage.FullName
        }

        $cnt = (Get-ChildItem $stage.FullName -Filter "*.jpg").Count
        Write-Host "project=$ProjectName  images=$cnt  -> ${ZHOST}:${ZODM}/$ProjectName/images"

        # 2) 転送
        Invoke-SSH "rm -rf ${ZODM}/$ProjectName && mkdir -p ${ZODM}/$ProjectName/images"
        Invoke-Transfer $stage.FullName "${ZHOST}:${ZODM}/$ProjectName/images"
        Remove-Item -Recurse -Force $stage.FullName

        # 3) リモートのメモリ上限計算
        $memBytes = Invoke-SSH "docker info --format '{{.MemTotal}}' 2>/dev/null || echo 0" 2>$null
        $memBytes = ($memBytes -replace '[^0-9]', '')
        $MEM_ARGS = ""
        if ($memBytes -match '^\d+$' -and [long]$memBytes -gt 0) {
            $limit    = [long]([long]$memBytes * 85 / 100)
            $MEM_ARGS = "--memory=$limit --memory-swap=$limit"
        }
        $PARGS = Build-PipelineArgs
        Write-Host "mem=$( if ($MEM_ARGS) { $MEM_ARGS } else { '無制限' })  args=$PARGS"

        # 4) デタッチ起動
        Invoke-SSH "docker rm -f $NAME 2>/dev/null; docker run -d --name $NAME $MEM_ARGS -v ${ZODM}:/datasets opendronemap/odm --project-path /datasets $PARGS $ProjectName"
        Write-Host "起動しました。進捗: scripts\build-ortho-z.ps1 status $ProjectName"
    }

    "status" {
        if (-not $ProjectName) { Write-Error "ProjectName を指定してください"; exit 1 }
        $NAME = Get-ContainerName $ProjectName
        Invoke-SSH @(
            "echo '--- state ---'",
            "; docker ps -a --filter name=$NAME --format '{{.Status}} (exit {{.State.ExitCode}})' 2>/dev/null || docker ps -a --filter name=$NAME --format '{{.Status}}'",
            "; echo '--- free ---'",
            "; free -h | awk '/Mem:|Swap:/{print}'",
            "; echo '--- log tail ---'",
            "; docker logs --tail 12 $NAME 2>&1 | sed 's/\x1b\[[0-9;]*m//g'"
        ) -join ""
    }

    "fetch" {
        if (-not $ProjectName) { Write-Error "ProjectName を指定してください"; exit 1 }
        $DST = Join-Path $repoRoot "tmp\odm\${ProjectName}_z"
        New-Item -ItemType Directory -Force -Path $DST | Out-Null
        Write-Host "回収 -> $DST"

        $dstOrtho = Join-Path $DST "odm_orthophoto"
        Invoke-Fetch "${ZHOST}:${ZODM}/$ProjectName/odm_orthophoto" $dstOrtho

        $TIF = Join-Path $dstOrtho "odm_orthophoto.tif"
        if (Test-Path $TIF) {
            docker run --rm -v "${DST}:/d" ghcr.io/osgeo/gdal:alpine-small-latest `
                gdal_translate -of PNG -scale /d/odm_orthophoto/odm_orthophoto.tif /d/ortho_preview.png 2>&1 | Out-Null
            docker run --rm -v "${DST}:/d" ghcr.io/osgeo/gdal:alpine-small-latest `
                gdalinfo /d/odm_orthophoto/odm_orthophoto.tif 2>&1 | Select-String -Pattern "Size is|Pixel Size"
            Write-Host "オルソ    : $TIF"
            $preview = Join-Path $DST "ortho_preview.png"
            if (Test-Path $preview) { Write-Host "プレビュー: $preview" }
        } else {
            Write-Warning "${TIF} が見つかりません (まだ生成前か失敗の可能性。status を確認)"
        }
    }

    "kill" {
        if (-not $ProjectName) { Write-Error "ProjectName を指定してください"; exit 1 }
        $NAME = Get-ContainerName $ProjectName
        Invoke-SSH "docker rm -f $NAME; echo killed; free -h | awk '/Mem:/{print}'"
    }
}
