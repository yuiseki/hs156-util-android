#!/usr/bin/env bash
#
# HS156 セッションのオルソを メモリの大きいリモート Linux ホスト上で構築する。
# (ノート PC の Docker はメモリが小さく、高解像 DEM 生成で OOM しやすいため)
#
# SSH 接続が途中で切れても困らないよう、ODM はリモートでデタッチ実行し、
# run / status / fetch のサブコマンドに分ける。
#
# 使い方:
#   ZHOST=<ssh先> scripts/build-ortho-z.sh run <SESSION_DIR> [PROJECT]  # 選別→転送→デタッチ起動
#   ZHOST=<ssh先> scripts/build-ortho-z.sh status [PROJECT]            # コンテナ状態 + ログ末尾
#   ZHOST=<ssh先> scripts/build-ortho-z.sh fetch  [PROJECT]            # オルソ/プレビューを回収
#   ZHOST=<ssh先> scripts/build-ortho-z.sh kill   [PROJECT]            # 暴走時にコンテナ強制停止
#
#   設定はリポジトリ直下の .env からも読める (cp .env.example .env)。.env は gitignore 済み。
#   コマンドラインで渡した環境変数は .env より優先される。
#
#   環境変数 (.env or シェル):
#     ZHOST             SSH 先 (~/.ssh/config のホスト名。既定 odm-remote)
#     ZODM              リモートの ODM datasets ルート (既定 ~/hs156-odm)
#     IGNORE_GSD=1      --ignore-gsd を付ける (★スケール信頼時のみ。弱基線では OOM 危険)
#     FULL3D=1 / FAST=1 モード切替 (build-ortho.sh と同じ)
#     MIN_FEATURES / GPS_ACCURACY / ODM_ARGS
#
# 再発防止: リモート側の docker にも --memory/--memory-swap 上限を課す。暴走しても
#           コンテナだけ殺され (exit 137)、ホスト (sshd 等) は生き残り復旧できる。
#
set -euo pipefail

CMD="${1:-}"; shift || true
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# リポジトリ直下の .env から設定を読む (.env は gitignore 済み = 個人のホスト名/パスを書ける)。
# 既に環境にある変数は上書きしない (コマンドラインで渡した値が優先される)。
ENV_FILE="${REPO_ROOT}/.env"
if [ -f "${ENV_FILE}" ]; then
  while IFS= read -r line || [ -n "${line}" ]; do
    case "${line}" in ''|\#*) continue ;; esac
    key="${line%%=*}"; val="${line#*=}"
    key="$(printf '%s' "${key}" | tr -d '[:space:]')"
    [ -z "${key}" ] && continue
    if [ -z "${!key:-}" ]; then
      val="${val%\"}"; val="${val#\"}"; val="${val%\'}"; val="${val#\'}"
      export "${key}=${val}"
    fi
  done < "${ENV_FILE}"
fi

ZHOST="${ZHOST:-odm-remote}"
ZODM="${ZODM:-~/hs156-odm}"
SSH=(ssh -o ConnectTimeout=25 -o ServerAliveInterval=10 "${ZHOST}")

container_name() { echo "odm_${1//[^A-Za-z0-9_]/_}"; }

# --- パイプライン引数 (build-ortho.sh と同じ規則) ---
build_pipeline_args() {
  local mf="${MIN_FEATURES:-16000}" ga="${GPS_ACCURACY:-3}" args
  if [ "${FULL3D:-0}" = "1" ]; then
    args="--orthophoto-resolution 1 --pc-quality high --feature-quality ultra --gps-accuracy ${ga} --min-num-features ${mf}"
  elif [ "${FAST:-0}" = "1" ]; then
    args="--fast-orthophoto --min-num-features ${mf}"
  else
    args="--skip-3dmodel --pc-quality high --feature-quality ultra --orthophoto-resolution 1 --gps-accuracy ${ga} --min-num-features ${mf}"
  fi
  [ "${IGNORE_GSD:-0}" = "1" ] && args="${args} --ignore-gsd"
  [ "${AUTO_BOUNDARY:-1}" = "1" ] && args="${args} --auto-boundary"
  args="${args} --pc-filter ${PC_FILTER:-2}"
  echo "${args} ${ODM_ARGS:-}"
}

case "${CMD}" in
  run)
    SRC="${1:-}"; [ -d "${SRC:-}" ] || { echo "ERROR: SESSION_DIR を指定 (例: tmp/2026-06-15/001)" >&2; exit 1; }
    SRC="$(cd "${SRC}" && pwd)"
    DEFAULT_PROJECT="$(basename "$(dirname "${SRC}")")_$(basename "${SRC}")"
    PROJECT="${2:-${DEFAULT_PROJECT}}"
    NAME="$(container_name "${PROJECT}")"

    # 1) GPS タグ付きを選別してローカル staging へ
    STAGE="$(mktemp -d)"
    if [ "${INCLUDE_NOFIX:-0}" = "1" ]; then
      cp "${SRC}"/*.jpg "${STAGE}/"
    else
      python3 - "${SRC}" "${STAGE}" <<'PY'
import sys, glob, os, shutil
from PIL import Image
src, dst = sys.argv[1], sys.argv[2]
n = 0
for f in sorted(glob.glob(os.path.join(src, "*.jpg"))):
    gi = (Image.open(f)._getexif() or {}).get(34853, {})
    if 1 in gi and 2 in gi:
        shutil.copy2(f, os.path.join(dst, os.path.basename(f))); n += 1
print(f"選別: GPS タグ付き {n} 枚")
PY
    fi
    CNT="$(find "${STAGE}" -name '*.jpg' | wc -l | tr -d ' ')"
    echo "project=${PROJECT}  images=${CNT}  -> ${ZHOST}:${ZODM}/${PROJECT}/images"

    # 2) 転送
    "${SSH[@]}" "rm -rf ${ZODM}/${PROJECT} && mkdir -p ${ZODM}/${PROJECT}/images"
    rsync -az -e "ssh -o ConnectTimeout=25" "${STAGE}/" "${ZHOST}:${ZODM}/${PROJECT}/images/"
    rm -rf "${STAGE}"

    # 3) z の docker 利用可能メモリの ~85% を上限に
    MEMB="$("${SSH[@]}" "docker info --format '{{.MemTotal}}' 2>/dev/null || echo 0")"
    MEMB="$(echo "${MEMB}" | tr -dc '0-9')"
    MEM_ARGS=""
    if [ "${MEMB:-0}" -gt 0 ]; then
      LIMIT=$(( MEMB * 85 / 100 ))
      MEM_ARGS="--memory=${LIMIT} --memory-swap=${LIMIT}"
    fi
    PARGS="$(build_pipeline_args)"
    echo "mem=${MEM_ARGS:-無制限}  args=${PARGS}"

    # 4) デタッチ起動 (SSH が切れても回り続ける)
    "${SSH[@]}" "docker rm -f ${NAME} 2>/dev/null; docker run -d --name ${NAME} ${MEM_ARGS} \
      -v ${ZODM}:/datasets opendronemap/odm --project-path /datasets ${PARGS} ${PROJECT}"
    echo "起動しました。進捗: scripts/build-ortho-z.sh status ${PROJECT}"
    ;;

  status)
    PROJECT="${1:-}"; [ -n "${PROJECT}" ] || { echo "ERROR: PROJECT を指定" >&2; exit 1; }
    NAME="$(container_name "${PROJECT}")"
    "${SSH[@]}" "echo '--- state ---'; docker ps -a --filter name=${NAME} --format '{{.Status}} (exit {{.State.ExitCode}})' 2>/dev/null || docker ps -a --filter name=${NAME} --format '{{.Status}}';
      echo '--- free ---'; free -h | awk '/Mem:|Swap:/{print}';
      echo '--- log tail ---'; docker logs --tail 12 ${NAME} 2>&1 | sed 's/\x1b\[[0-9;]*m//g'"
    ;;

  fetch)
    PROJECT="${1:-}"; [ -n "${PROJECT}" ] || { echo "ERROR: PROJECT を指定" >&2; exit 1; }
    DST="${REPO_ROOT}/tmp/odm/${PROJECT}_z"
    mkdir -p "${DST}"
    echo "回収 -> ${DST}"
    rsync -az -e "ssh -o ConnectTimeout=25" \
      "${ZHOST}:${ZODM}/${PROJECT}/odm_orthophoto/" "${DST}/odm_orthophoto/" 2>/dev/null || true
    # プレビュー生成 (ローカル gdal)
    TIF="${DST}/odm_orthophoto/odm_orthophoto.tif"
    if [ -f "${TIF}" ]; then
      docker run --rm -v "${DST}":/d ghcr.io/osgeo/gdal:alpine-small-latest \
        gdal_translate -of PNG -scale /d/odm_orthophoto/odm_orthophoto.tif /d/ortho_preview.png >/dev/null 2>&1 || true
      docker run --rm -v "${DST}":/d ghcr.io/osgeo/gdal:alpine-small-latest \
        gdalinfo /d/odm_orthophoto/odm_orthophoto.tif 2>/dev/null | grep -iE "Size is|Pixel Size" || true
      echo "オルソ    : ${TIF}"
      [ -f "${DST}/ortho_preview.png" ] && echo "プレビュー: ${DST}/ortho_preview.png"
    else
      echo "WARN: ${TIF} が見つかりません (まだ生成前か失敗の可能性。status を確認)"
    fi
    ;;

  kill)
    PROJECT="${1:-}"; [ -n "${PROJECT}" ] || { echo "ERROR: PROJECT を指定" >&2; exit 1; }
    NAME="$(container_name "${PROJECT}")"
    "${SSH[@]}" "docker rm -f ${NAME}; echo killed; free -h | awk '/Mem:/{print}'"
    ;;

  *)
    echo "usage: $0 {run <SESSION_DIR> [PROJECT] | status [PROJECT] | fetch [PROJECT] | kill [PROJECT]}" >&2
    exit 1
    ;;
esac
