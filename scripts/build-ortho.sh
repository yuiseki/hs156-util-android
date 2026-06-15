#!/usr/bin/env bash
#
# HS156 セッションの写真から OpenDroneMap で簡易オルソを作る。
#
# GPS タグ付きの写真だけを自動選別して ODM に渡し、ジオリファレンス済みオルソと
# 確認用プレビュー PNG を生成する。
#
# 使い方:
#   scripts/build-ortho.sh <SESSION_DIR> [PROJECT_NAME]
#     例: scripts/build-ortho.sh tmp/2026-06-15/001
#   既定は「密MVS → 2.5D オルソ」(3Dメッシュを作らないのでクラッシュ回避・高精細)。
#   オルソは本質的に 2.5D の高さ場なので、道路など平面シーンに最適。
#
#   環境変数で調整:
#     FULL3D=1          フル3Dパイプライン (点群+3Dメッシュ+テクスチャ。要・横移動の効いた基線)
#     FAST=1            簡易・低解像度 (動作確認向け)
#     IGNORE_GSD=1      --ignore-gsd を付ける (★スケールが信頼できる時だけ。弱基線では
#                       出力範囲が暴走し OOM するので既定 OFF)
#     AUTO_BOUNDARY=0   --auto-boundary を無効化 (既定 ON。カメラGPSから境界を作り遠方の
#                       ゴミ点を捨てる=範囲暴走を抑える)
#     PC_FILTER=N       点群の外れ値除去の強さ (小さいほど積極的。既定 2、0 で無効)
#     ODM_MEM=64g       コンテナのメモリ上限 (既定: docker 利用可能メモリの ~85%)。
#                       上限を課すことで暴走時もコンテナだけ死にホストは無事になる
#     INCLUDE_NOFIX=1   GPS タグ無し(fix未確立)の写真も含める
#     MIN_FEATURES=N    --min-num-features (既定 16000)
#     GPS_ACCURACY=N    --gps-accuracy メートル (既定 3 = consumer GPS。GPS過信を防ぐ)
#     ODM_ARGS="..."    さらに追加で ODM に渡す引数
#
# 依存: docker (opendronemap/odm, ghcr.io/osgeo/gdal), python3 + Pillow (GPS 選別用)
#
set -euo pipefail

SRC="${1:-}"
if [ -z "${SRC}" ] || [ ! -d "${SRC}" ]; then
  echo "ERROR: セッションディレクトリを指定してください (例: scripts/build-ortho.sh tmp/2026-06-15/001)" >&2
  exit 1
fi
SRC="$(cd "${SRC}" && pwd)"

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# PROJECT_NAME 省略時は セッションパス末尾2階層から (例: 2026-06-15_001)
DEFAULT_PROJECT="$(basename "$(dirname "${SRC}")")_$(basename "${SRC}")"
PROJECT="${2:-${DEFAULT_PROJECT}}"

ODM_ROOT="${REPO_ROOT}/tmp/odm"
PROJECT_DIR="${ODM_ROOT}/${PROJECT}"
IMAGES_DIR="${PROJECT_DIR}/images"

MIN_FEATURES="${MIN_FEATURES:-16000}"
GPS_ACCURACY="${GPS_ACCURACY:-3}"
EXTRA_ARGS="${ODM_ARGS:-}"

command -v docker >/dev/null 2>&1 || { echo "ERROR: docker が必要です" >&2; exit 1; }

# --- ODM パイプライン引数 ---
if [ "${FULL3D:-0}" = "1" ]; then
  # フル3D (点群+3Dメッシュ+テクスチャ)。弱基線では mesh が 0 面でクラッシュしやすい
  MODE="full-3d (フル3D・点群/メッシュ込み)"
  PIPELINE_ARGS="--orthophoto-resolution 1 --pc-quality high --feature-quality ultra --gps-accuracy ${GPS_ACCURACY} --min-num-features ${MIN_FEATURES}"
elif [ "${FAST:-0}" = "1" ]; then
  # 疎な点群から 2.5D。動作確認向けの低解像度
  MODE="fast (簡易・低解像度)"
  PIPELINE_ARGS="--fast-orthophoto --min-num-features ${MIN_FEATURES}"
else
  # 既定: 密MVS → 2.5D オルソ (3Dメッシュは作らないのでクラッシュ回避・高精細)
  MODE="dense (密MVS・2.5Dオルソ・3Dメッシュ無し)"
  PIPELINE_ARGS="--skip-3dmodel --pc-quality high --feature-quality ultra --orthophoto-resolution 1 --gps-accuracy ${GPS_ACCURACY} --min-num-features ${MIN_FEATURES}"
fi

# --ignore-gsd は opt-in (IGNORE_GSD=1)。弱基線でスケール推定が "off" だと出力範囲が
# 暴走し OOM するため、既定では付けない (GSD が解像度を妥当に頭打ちにする)。
if [ "${IGNORE_GSD:-0}" = "1" ]; then
  PIPELINE_ARGS="${PIPELINE_ARGS} --ignore-gsd"
fi

# --auto-boundary (既定 ON): カメラ GPS から境界を作り、遠方に飛んだゴミ点を範囲外として捨てる。
# 弱基線で再構成範囲が暴走 (テラpx 化) するのを直接抑える。AUTO_BOUNDARY=0 で無効化。
if [ "${AUTO_BOUNDARY:-1}" = "1" ]; then
  PIPELINE_ARGS="${PIPELINE_ARGS} --auto-boundary"
fi
# 統計的外れ値除去を既定より強める (小さいほど積極的に除去。ODM 既定 5 → 2)。PC_FILTER=0 で無効。
PIPELINE_ARGS="${PIPELINE_ARGS} --pc-filter ${PC_FILTER:-2}"

# --- メモリ上限 (再発防止): コンテナにメモリ/スワップ上限を課す ---
# 暴走しても殺されるのはコンテナだけ (exit 137) でホストは無事 → SSH も生き残り復旧可能。
# 既定は docker が使えるメモリの ~85%。ODM_MEM=64g 等で明示指定可。
if [ -n "${ODM_MEM:-}" ]; then
  MEM_LIMIT="${ODM_MEM}"
else
  MEM_TOTAL_BYTES="$(docker info --format '{{.MemTotal}}' 2>/dev/null || echo 0)"
  if [ "${MEM_TOTAL_BYTES}" -gt 0 ] 2>/dev/null; then
    MEM_LIMIT="$(( MEM_TOTAL_BYTES * 85 / 100 ))"
  else
    MEM_LIMIT=""
  fi
fi
MEM_ARGS=""
if [ -n "${MEM_LIMIT}" ]; then
  # --memory-swap = --memory でスワップ膨張を禁止 (スワップ・スラッシングによるホスト固着を防ぐ)
  MEM_ARGS="--memory=${MEM_LIMIT} --memory-swap=${MEM_LIMIT}"
fi

echo "src     : ${SRC}"
echo "project : ${PROJECT}"
echo "images  : ${IMAGES_DIR}"
echo "mode    : ${MODE}"
echo "memory  : ${MEM_ARGS:-(無制限 — 注意)}"
echo "ignore-gsd: $([ "${IGNORE_GSD:-0}" = "1" ] && echo "ON" || echo "OFF (既定)")"

# --- 入力選別: GPS タグ付き写真だけを images/ にコピー ---
rm -rf "${PROJECT_DIR}"
mkdir -p "${IMAGES_DIR}"

if [ "${INCLUDE_NOFIX:-0}" = "1" ]; then
  echo "選別: 全写真 (INCLUDE_NOFIX=1)"
  cp "${SRC}"/*.jpg "${IMAGES_DIR}/"
elif python3 -c "import PIL" >/dev/null 2>&1; then
  python3 - "${SRC}" "${IMAGES_DIR}" <<'PY'
import sys, glob, os, shutil
from PIL import Image
src, dst = sys.argv[1], sys.argv[2]
n = 0
for f in sorted(glob.glob(os.path.join(src, "*.jpg"))):
    gi = (Image.open(f)._getexif() or {}).get(34853, {})
    if 1 in gi and 2 in gi:  # GPSLatitudeRef + GPSLatitude
        shutil.copy2(f, os.path.join(dst, os.path.basename(f)))
        n += 1
print(f"選別: GPS タグ付き {n} 枚をコピー")
PY
else
  echo "WARN: python3/Pillow が無いため選別できません。全写真を使用します" >&2
  cp "${SRC}"/*.jpg "${IMAGES_DIR}/"
fi

COUNT="$(find "${IMAGES_DIR}" -maxdepth 1 -name '*.jpg' | wc -l | tr -d ' ')"
if [ "${COUNT}" -lt 5 ]; then
  echo "ERROR: 入力が ${COUNT} 枚しかありません。ODM には最低数枚必要です" >&2
  exit 1
fi
echo "入力枚数: ${COUNT}"

# --- ODM 実行 (fast-orthophoto) ---
RUN_LOG="${PROJECT_DIR}/odm_run.log"
echo "ODM 実行中... (ログ: ${RUN_LOG})"
# shellcheck disable=SC2086
docker run --rm ${MEM_ARGS} -v "${ODM_ROOT}":/datasets opendronemap/odm \
  --project-path /datasets ${PIPELINE_ARGS} ${EXTRA_ARGS} "${PROJECT}" > "${RUN_LOG}" 2>&1 || {
    echo "ERROR: ODM が異常終了しました。末尾ログ:" >&2
    tail -20 "${RUN_LOG}" >&2
    exit 1
  }

# --- 結果サマリ ---
echo
echo "=== 再構成サマリ ==="
grep -E "Reconstruction [0-9]+:" "${RUN_LOG}" | tail -10 || echo "(再構成情報なし)"

TIF="${PROJECT_DIR}/odm_orthophoto/odm_orthophoto.tif"
if [ ! -f "${TIF}" ]; then
  echo "WARN: オルソ tif が生成されませんでした (アラインが足りない可能性)" >&2
  exit 1
fi

# --- プレビュー PNG ---
PREVIEW="${PROJECT_DIR}/ortho_preview.png"
docker run --rm -v "${PROJECT_DIR}":/d ghcr.io/osgeo/gdal:alpine-small-latest \
  gdal_translate -of PNG -scale /d/odm_orthophoto/odm_orthophoto.tif /d/ortho_preview.png >/dev/null 2>&1 || true

echo
echo "完了:"
echo "  オルソ    : ${TIF}"
[ -f "${PREVIEW}" ] && echo "  プレビュー: ${PREVIEW}"
# フル3Dパイプライン時の 3D 成果物 (ビルなど立体構造の確認用)
LAZ="${PROJECT_DIR}/odm_georeferencing/odm_georeferenced_model.laz"
OBJ="${PROJECT_DIR}/odm_texturing/odm_textured_model_geo.obj"
if [ -f "${LAZ}" ]; then echo "  点群      : ${LAZ}"; fi
if [ -f "${OBJ}" ]; then echo "  3Dメッシュ: ${OBJ}"; fi
exit 0
