#!/usr/bin/env bash
#
# HS156 Util の撮影セッションを Android 端末から吸い出す。
#
# 端末上の Pictures/yyyy-MM-dd/NNN/ (写真 + session.log) を、
# セッション構造を保ったまま手元へ pull する。
#
# 使い方:
#   scripts/pull-sessions.sh [DEST_DIR]
#     DEST_DIR 省略時は リポジトリの tmp/ に吸い出す。
#   ADB=/path/to/adb scripts/pull-sessions.sh   # adb を明示指定したいとき
#
set -euo pipefail

PKG="net.yuiseki.hs156util"
REMOTE="/sdcard/Android/data/${PKG}/files/Pictures"

# --- adb を探す (ADB 環境変数 > PATH > 既定 SDK パス) ---
ADB="${ADB:-}"
if [ -z "${ADB}" ]; then
  if command -v adb >/dev/null 2>&1; then
    ADB="adb"
  elif [ -n "${ANDROID_HOME:-}" ] && [ -x "${ANDROID_HOME}/platform-tools/adb" ]; then
    ADB="${ANDROID_HOME}/platform-tools/adb"
  elif [ -x "${HOME}/Library/Android/sdk/platform-tools/adb" ]; then
    ADB="${HOME}/Library/Android/sdk/platform-tools/adb"
  else
    echo "ERROR: adb が見つかりません。ANDROID_HOME か PATH を設定するか ADB= で指定してください" >&2
    exit 1
  fi
fi

# --- 吸い出し先 ---
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="${1:-${REPO_ROOT}/tmp}"
mkdir -p "${DEST}"

# --- 端末接続チェック ---
if ! "${ADB}" get-state >/dev/null 2>&1; then
  echo "ERROR: 端末が接続されていません (\`${ADB} devices\` で確認)" >&2
  exit 1
fi

echo "device : $("${ADB}" devices -l | sed -n '2p')"
echo "remote : ${REMOTE}"
echo "dest   : ${DEST}"
echo

# --- 日付ディレクトリを走査 ---
dates="$("${ADB}" shell "ls -1 ${REMOTE}" 2>/dev/null | tr -d '\r' | grep -E '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' || true)"
if [ -z "${dates}" ]; then
  echo "セッションディレクトリ (yyyy-MM-dd/NNN) が見つかりません。"
  exit 0
fi

total_photos=0
total_sessions=0
for d in ${dates}; do
  sessions="$("${ADB}" shell "ls -1 ${REMOTE}/${d}" 2>/dev/null | tr -d '\r' | grep -E '^[0-9]{3}$' || true)"
  for s in ${sessions}; do
    out="${DEST}/${d}/${s}"
    mkdir -p "${out}"
    # ディレクトリ内容を pull (-a で mtime 保持。未対応 adb は通常 pull にフォールバック)
    "${ADB}" pull -a "${REMOTE}/${d}/${s}/." "${out}" >/dev/null 2>&1 \
      || "${ADB}" pull "${REMOTE}/${d}/${s}/." "${out}" >/dev/null
    cnt="$(find "${out}" -maxdepth 1 -name '*.jpg' | wc -l | tr -d ' ')"
    log="no"; [ -f "${out}/session.log" ] && log="yes"
    printf "  %s/%s : %3s 枚 (session.log=%s)\n" "${d}" "${s}" "${cnt}" "${log}"
    total_photos=$((total_photos + cnt))
    total_sessions=$((total_sessions + 1))
  done
done

echo
echo "完了: ${total_sessions} セッション / ${total_photos} 枚 -> ${DEST}"
