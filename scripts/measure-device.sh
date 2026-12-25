#!/usr/bin/env bash
#
# 真机测量通道：构建 → 安装 → 带 DEBUG 驱动参数启动并抓控制台 → 出测量卡。
#
# 用法：  make measure-device      （等价：bash scripts/measure-device.sh）
#
# 环境变量：
#   UDID             设备，默认且只允许 iPhone 17
#   TEAM             DEVELOPMENT_TEAM，默认 P7595YVTRB。构建带 -allowProvisioningUpdates：
#                    Whale 的 App Group 与 Push 都要具体 App ID，通配 profile 带不了
#                    （见 ios/README.md 的签名段）。副作用只落在 dev.dsh.Whale 及两个
#                    扩展的 App ID/profile 上。
#   ORIGIN           链路 origin，默认 2026-10-18 实测可用的中继；隧道换了就覆盖它
#   PAIR=1           先取一次性配对令牌，再以 -WhaleBootstrapToken 启动（默认关）
#   TOKEN_URL        配对令牌路由，默认本机宿主的 loopback 路由
#   SESSION          启动后打开的会话 id，以 -WhaleOpenURL whale://session/<id> 交给 App。
#                    不填就要在抓取期间手动打开一场会话：没有打开过会话的日志缺对齐与基线，出不了卡
#   EXTRA_ARGS       额外 DEBUG 驱动参数（按空格切分）
#   CAPTURE_SECONDS  抓取时长，默认 120
#   SKIP_BUILD=1     跳过构建（产物已在）
#   PARSE_ONLY=<log> 不碰设备，只把已有日志解析成卡片
#
# 令牌只活在启动 App 的那条命令里：不回显、不进构建日志、不进卡片。
# 原始日志是设备控制台原文，引用前按需脱敏。

set -uo pipefail

UDID="${UDID:-00008150-001C225C3EBB401C}"
BUNDLE_ID="dev.dsh.Whale"
TEAM="${TEAM:-P7595YVTRB}"
ORIGIN="${ORIGIN:-wss://8957f5eb13560cdc.dsh-market.com}"
PAIR="${PAIR:-0}"
# The desktop host picks a fresh port on every restart, so the token route has to be
# discovered rather than assumed: a hardcoded 49443 works until the first restart.
HOST_PORT="${HOST_PORT:-$(lsof -nP -iTCP -sTCP:LISTEN 2>/dev/null | awk '/DeepSeek/ {split($9,a,":"); print a[2]; exit}')}"
TOKEN_URL="${TOKEN_URL:-http://127.0.0.1:${HOST_PORT:-49443}/remote-bridge/pair/token}"
SESSION="${SESSION:-}"
CAPTURE_SECONDS="${CAPTURE_SECONDS:-120}"
SKIP_BUILD="${SKIP_BUILD:-0}"
PARSE_ONLY="${PARSE_ONLY:-}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REMOTE="$ROOT/ios"
RAW_DIR="$ROOT/docs/evidence/raw"
PARSER="$ROOT/scripts/measure-card.py"
# This lane's own products directory: the measure lane rebuilds the app itself and installs
# what it just built, so it must not share a directory with a hand-run build (that build is
# `build/dd-foundation`, and it is often the unsigned `CODE_SIGNING_ALLOWED=NO` probe). One
# variable, so the build and the install cannot point at two different .app files again.
DD="$REMOTE/build/dd-measure"
APP="$DD/Build/Products/Debug-iphoneos/Whale.app"

die() { printf '%s\n' "$*" >&2; exit 1; }
say() { printf '%s\n' "$*"; }

if [ -n "$PARSE_ONLY" ]; then
  [ -f "$PARSE_ONLY" ] || die "找不到日志：$PARSE_ONLY"
  [ -f "$PARSER" ] || die "找不到解析器：$PARSER"
  exec python3 "$PARSER" "$PARSE_ONLY" --pairing unknown
fi

case "$CAPTURE_SECONDS" in
  ''|*[!0-9]*) die "CAPTURE_SECONDS 必须是正整数，现在是：$CAPTURE_SECONDS" ;;
esac
[ "$CAPTURE_SECONDS" -gt 0 ] || die "CAPTURE_SECONDS 必须大于 0"

# App 只认会话 id，也没有发提示词的启动参数。旧用法在构建之前就报错，不让它悄悄失效。
[ -z "${PROMPT:-}" ] || die "PROMPT 已不支持：App 没有发送提示词的启动参数。请在抓取期间手动发送。"
[ "$SESSION" != "first" ] || die "SESSION=first 已不支持：请填具体的会话 id，或留空后在抓取期间手动打开会话。"
# 与 App 的 DeepLink.identifier 同一套限制：最长 200，不含空白、控制字符与斜杠。
case "$SESSION" in
  *[[:space:][:cntrl:]/]*) die "SESSION 不是合法的会话 id：不能包含空白、控制字符或斜杠" ;;
esac
[ "${#SESSION}" -le 200 ] || die "SESSION 太长：会话 id 最多 200 个字符"

mkdir -p "$RAW_DIR"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
RAW="$RAW_DIR/$STAMP-measure-device.log"
CARD="$RAW_DIR/$STAMP-measure-device.card.txt"
BUILD_LOG="$RAW_DIR/$STAMP-measure-device-build.log"

# 设备在册不等于能用：unavailable 的设备照样出现在列表里，硬跑只会得到 CoreDevice 4016。
DEV_LINE="$(xcrun devicectl list devices 2>/dev/null | grep -F "$UDID" || true)"
[ -n "$DEV_LINE" ] || die "devicectl 看不到设备 ${UDID}。先插线、解锁、信任此电脑。"
case "$DEV_LINE" in
  *unavailable*) die "设备在册但状态 unavailable，装不了：$(printf '%s' "$DEV_LINE" | sed 's/^ *//')" ;;
esac
say "==> 设备就绪：$(printf '%s' "$DEV_LINE" | sed 's/^ *//')"

if [ "$SKIP_BUILD" != "1" ]; then
  say "==> 构建 Whale（Debug / iphoneos / generic，-allowProvisioningUpdates）"
  ( cd "$REMOTE" && xcodebuild -project Whale.xcodeproj -scheme Whale \
      -sdk iphoneos -destination 'generic/platform=iOS' \
      -configuration Debug -derivedDataPath "$DD" \
      DEVELOPMENT_TEAM="$TEAM" CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates \
      build ) >"$BUILD_LOG" 2>&1
  build_status=$?
  tail -n 12 "$BUILD_LOG"
  [ "$build_status" -eq 0 ] || die "构建失败（完整输出：${BUILD_LOG}）"
fi
[ -d "$APP" ] || die "构建产物不存在：${APP}（先去掉 SKIP_BUILD 跑一次）"

say "==> 安装 $APP"
xcrun devicectl device install app --device "$UDID" "$APP" || die "安装失败"

ARGS=(-WhaleOrigin "$ORIGIN")
if [ -n "$SESSION" ]; then
  SESSION_URL="$(python3 -c 'import sys, urllib.parse
print("whale://session/" + urllib.parse.quote(sys.argv[1], safe=""))' "$SESSION")" || die "SESSION 编码失败"
  ARGS+=(-WhaleOpenURL "$SESSION_URL")
  [ "$PAIR" != "1" ] || say "==> 注意：PAIR=1 时会话可能在配对完成前就打开。没出卡就去掉 PAIR=1 再跑一次。"
else
  say "==> 没有指定 SESSION：App 启动后请在手机上打开一场会话"
fi
if [ -n "${EXTRA_ARGS:-}" ]; then
  read -r -a EXTRA <<<"$EXTRA_ARGS"
  ARGS+=("${EXTRA[@]}")
fi

# 令牌 30 秒就过期：取完立刻启动，中间不插任何慢操作。
PAIRING=no
if [ "$PAIR" = "1" ]; then
  # The host answers this route only once its bridge is mounted, and a restart leaves a
  # gap of seconds to a minute. Retrying here is what keeps a lane run from failing on
  # a race it can wait out — the token itself still expires in 30 s, so the retry loop
  # ends the moment a token arrives.
  TOKEN=""
  for attempt in 1 2 3 4 5 6 7 8 9 10 11 12; do
    TOKEN="$(curl -fsS --max-time 5 "$TOKEN_URL" 2>/dev/null \
      | python3 -c 'import json,sys
try:
    print(json.load(sys.stdin).get("token", ""))
except Exception:
    print("")' 2>/dev/null)"
    [ -n "$TOKEN" ] && break
    say "==> 令牌路由未就绪（第 ${attempt} 次），5 秒后重试"
    sleep 5
  done
  [ -n "$TOKEN" ] || die "取配对令牌失败：${TOKEN_URL}（重试 12 次仍无 token：宿主没起、路由不是 loopback，或返回里没有 token）"
  ARGS+=(-WhaleBootstrapToken "$TOKEN")
  PAIRING=yes
  say "==> 配对路径：取了一次性令牌后立即启动（令牌不回显）"
else
  say "==> 配对路径：沿用设备上已存的设备令牌"
fi

say "==> 启动并抓控制台 ${CAPTURE_SECONDS}s（驱动参数的值不回显）→ ${RAW#"$ROOT"/}"
# devicectl 会把 -WhaleBootstrapToken 拆成短选项簇并撞上它自己的 -t，所以 App 参数一律放在 -- 之后。
xcrun devicectl device process launch --console --device "$UDID" --terminate-existing -- \
  "$BUNDLE_ID" "${ARGS[@]}" >"$RAW" 2>&1 &
launch_pid=$!

waited=0
while [ "$waited" -lt "$CAPTURE_SECONDS" ]; do
  kill -0 "$launch_pid" 2>/dev/null || break
  sleep 1
  waited=$((waited + 1))
done
xcrun devicectl device process terminate --device "$UDID" "$BUNDLE_ID" >/dev/null 2>&1 || true
wait "$launch_pid" 2>/dev/null || true

say ""
say "==> 原始日志：${RAW#"$ROOT"/}"
say "==> 构建日志：${BUILD_LOG#"$ROOT"/}"

# 锁屏时装得上、起不来：这种日志里一条 App 行都没有，先说清原因，别让它看起来像解析器坏了。
if grep -q 'could not be, unlocked' "$RAW" 2>/dev/null; then
  die "App 没起来：设备锁屏（devicectl 报 Locked）。解锁后重跑；本轮没有抓到任何测量日志。"
fi

CARD_TEXT="$(python3 "$PARSER" "$RAW" --pairing "$PAIRING")"
parse_status=$?
if [ "$parse_status" -ne 0 ]; then
  [ -n "$SESSION" ] || say "==> 提示：本轮没有指定 SESSION，抓取期间也要手动打开过会话才能出卡" >&2
  die "测量卡没能生成（解析器退出码 ${parse_status}）：原始日志在上面那个路径，缺哪一族见上方 stderr"
fi

printf '%s\n' "$CARD_TEXT" >"$CARD"
say "==> 测量卡：  ${CARD#"$ROOT"/}"
say ""
printf '%s\n' "$CARD_TEXT"
