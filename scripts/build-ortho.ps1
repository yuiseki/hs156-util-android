#Requires -Version 5.1
<#
.SYNOPSIS
  HS156 セッションの写真から OpenDroneMap で簡易オルソを作る。

.DESCRIPTION
  GPS タグ付きの写真だけを自動選別して ODM に渡し、ジオリファレンス済みオルソと
  確認用プレビュー PNG を生成する。

.PARAMETER SessionDir
  セッションディレクトリ (例: tmp\2026-06-15\001)

.PARAMETER ProjectName
  ODM プロジェクト名 (省略時: yyyy-MM-dd_NNN)

.EXAMPLE
  scripts\build-ortho.ps1 tmp\2026-06-15\001
  $env:FULL3D=1; scripts\build-ortho.ps1 tmp\2026-06-15\001

.NOTES
  環境変数で動作を調整できます (bash 版と同じ規則):
    FULL3D=1        フル3Dパイプライン
    FAST=1          簡易・低解像度
    IGNORE_GSD=1    --ignore-gsd を付ける (弱基線では OOM 危険)
    AUTO_BOUNDARY=0 --auto-boundary を無効化 (既定 ON)
    PC_FILTER=N     点群外れ値除去の強さ (既定 2)
    ODM_MEM=64g     コンテナメモリ上限
    INCLUDE_NOFIX=1 GPS タグ無し写真も含める
    MIN_FEATURES=N  (既定 16000)
    GPS_ACCURACY=N  メートル (既定 3)
    ODM_ARGS="..."  追加 ODM 引数
#>
param(
    [Parameter(Mandatory)][string]$SessionDir,
    [string]$ProjectName = ""
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path $SessionDir -PathType Container)) {
    Write-Error "セッションディレクトリが見つかりません: $SessionDir"
    exit 1
}
$SRC = (Resolve-Path $SessionDir).Path

$repoRoot = Split-Path -Parent $PSScriptRoot

# プロジェクト名 (省略時: 日付_NNN)
if (-not $ProjectName) {
    $ProjectName = "$(Split-Path -Leaf (Split-Path -Parent $SRC))_$(Split-Path -Leaf $SRC)"
}

$ODM_ROOT    = Join-Path $repoRoot "tmp\odm"
$PROJECT_DIR = Join-Path $ODM_ROOT $ProjectName
$IMAGES_DIR  = Join-Path $PROJECT_DIR "images"

$MIN_FEATURES = if ($env:MIN_FEATURES) { $env:MIN_FEATURES } else { "16000" }
$GPS_ACCURACY = if ($env:GPS_ACCURACY) { $env:GPS_ACCURACY } else { "3" }
$EXTRA_ARGS   = if ($env:ODM_ARGS)     { $env:ODM_ARGS }     else { "" }

if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    Write-Error "docker が必要です"
    exit 1
}

# --- ODM パイプライン引数 ---
if ($env:FULL3D -eq "1") {
    $MODE          = "full-3d (フル3D・点群/メッシュ込み)"
    $PIPELINE_ARGS = "--orthophoto-resolution 1 --pc-quality high --feature-quality ultra --gps-accuracy $GPS_ACCURACY --min-num-features $MIN_FEATURES"
} elseif ($env:FAST -eq "1") {
    $MODE          = "fast (簡易・低解像度)"
    $PIPELINE_ARGS = "--fast-orthophoto --min-num-features $MIN_FEATURES"
} else {
    $MODE          = "dense (密MVS・2.5Dオルソ・3Dメッシュ無し)"
    $PIPELINE_ARGS = "--skip-3dmodel --pc-quality high --feature-quality ultra --orthophoto-resolution 1 --gps-accuracy $GPS_ACCURACY --min-num-features $MIN_FEATURES"
}

if ($env:IGNORE_GSD -eq "1")    { $PIPELINE_ARGS += " --ignore-gsd" }
if ($env:AUTO_BOUNDARY -ne "0") { $PIPELINE_ARGS += " --auto-boundary" }
$pcFilter      = if ($env:PC_FILTER) { $env:PC_FILTER } else { "2" }
$PIPELINE_ARGS += " --pc-filter $pcFilter"

# --- メモリ上限 ---
$MEM_ARGS = ""
if ($env:ODM_MEM) {
    $MEM_ARGS = "--memory=$($env:ODM_MEM) --memory-swap=$($env:ODM_MEM)"
} else {
    $memBytes = docker info --format '{{.MemTotal}}' 2>$null
    if ($memBytes -match '^\d+$' -and [long]$memBytes -gt 0) {
        $limit    = [long]([long]$memBytes * 85 / 100)
        $MEM_ARGS = "--memory=$limit --memory-swap=$limit"
    }
}

Write-Host "src     : $SRC"
Write-Host "project : $ProjectName"
Write-Host "images  : $IMAGES_DIR"
Write-Host "mode    : $MODE"
Write-Host "memory  : $(if ($MEM_ARGS) { $MEM_ARGS } else { '(無制限 — 注意)' })"
Write-Host "ignore-gsd: $(if ($env:IGNORE_GSD -eq '1') { 'ON' } else { 'OFF (既定)' })"

# --- 入力選別: GPS タグ付き写真だけを images/ にコピー ---
if (Test-Path $PROJECT_DIR) { Remove-Item -Recurse -Force $PROJECT_DIR }
New-Item -ItemType Directory -Force -Path $IMAGES_DIR | Out-Null

if ($env:INCLUDE_NOFIX -eq "1") {
    Write-Host "選別: 全写真 (INCLUDE_NOFIX=1)"
    Copy-Item "$SRC\*.jpg" $IMAGES_DIR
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
                shutil.copy2(f, os.path.join(dst, os.path.basename(f)))
                n += 1
        except Exception:
            pass
    print(f"選別: GPS タグ付き {n} 枚をコピー")
except ImportError:
    print("WARN: Pillow が無いため全写真を使用します", file=sys.stderr)
    for f in sorted(glob.glob(os.path.join(sys.argv[1], "*.jpg"))):
        shutil.copy2(f, os.path.join(sys.argv[2], os.path.basename(f)))
"@
    python3 -c $pyScript $SRC $IMAGES_DIR
} else {
    Write-Warning "python3 が無いため選別できません。全写真を使用します"
    Copy-Item "$SRC\*.jpg" $IMAGES_DIR
}

$COUNT = (Get-ChildItem -Path $IMAGES_DIR -Filter "*.jpg" -File).Count
if ($COUNT -lt 5) {
    Write-Error "入力が $COUNT 枚しかありません。ODM には最低数枚必要です"
    exit 1
}
Write-Host "入力枚数: $COUNT"

# Docker Desktop は Windows パスを自動変換する
$RUN_LOG = Join-Path $PROJECT_DIR "odm_run.log"
Write-Host "ODM 実行中... (ログ: $RUN_LOG)"

$dockerArgs = @("run", "--rm")
if ($MEM_ARGS) { $dockerArgs += $MEM_ARGS.Split(" ") }
$dockerArgs += @("-v", "${ODM_ROOT}:/datasets", "opendronemap/odm",
                 "--project-path", "/datasets")
$dockerArgs += $PIPELINE_ARGS.Split(" ", [System.StringSplitOptions]::RemoveEmptyEntries)
if ($EXTRA_ARGS) { $dockerArgs += $EXTRA_ARGS.Split(" ", [System.StringSplitOptions]::RemoveEmptyEntries) }
$dockerArgs += $ProjectName

& docker @dockerArgs 2>&1 | Tee-Object -FilePath $RUN_LOG
if ($LASTEXITCODE -ne 0) {
    Write-Error "ODM が異常終了しました。末尾ログ:"
    Get-Content $RUN_LOG -Tail 20 | Write-Host
    exit 1
}

# --- 結果サマリ ---
Write-Host ""
Write-Host "=== 再構成サマリ ==="
$summary = Get-Content $RUN_LOG | Select-String "Reconstruction \d+:" | Select-Object -Last 10
if ($summary) { $summary | ForEach-Object { Write-Host $_.Line } } else { Write-Host "(再構成情報なし)" }

$TIF = Join-Path $PROJECT_DIR "odm_orthophoto\odm_orthophoto.tif"
if (-not (Test-Path $TIF)) {
    Write-Warning "オルソ tif が生成されませんでした (アラインが足りない可能性)"
    exit 1
}

# --- プレビュー PNG ---
$PREVIEW = Join-Path $PROJECT_DIR "ortho_preview.png"
docker run --rm -v "${PROJECT_DIR}:/d" ghcr.io/osgeo/gdal:alpine-small-latest `
    gdal_translate -of PNG -scale /d/odm_orthophoto/odm_orthophoto.tif /d/ortho_preview.png 2>&1 | Out-Null

Write-Host ""
Write-Host "完了:"
Write-Host "  オルソ    : $TIF"
if (Test-Path $PREVIEW) { Write-Host "  プレビュー: $PREVIEW" }
$LAZ = Join-Path $PROJECT_DIR "odm_georeferencing\odm_georeferenced_model.laz"
$OBJ = Join-Path $PROJECT_DIR "odm_texturing\odm_textured_model_geo.obj"
if (Test-Path $LAZ) { Write-Host "  点群      : $LAZ" }
if (Test-Path $OBJ) { Write-Host "  3Dメッシュ: $OBJ" }
