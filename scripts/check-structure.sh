#!/usr/bin/env bash
#
# 结构校验：只读、幂等、退出码可判定（有问题非 0）。
#
# 校验三件事：
#   1. 应当存在的文件还在；
#   2. .agents/notes/ 下的记录，路径与头部格式符合其 README.md 的规则；
#   3. 手写文档里写下的相对链接都指向真实存在的路径（README.md、AGENTS.md、
#      README.zh-CN.md、ios/README.md、docs/*.md 与 .agents/notes/ 下的记录）。
#
# 用法：bash scripts/check-structure.sh   （或 make structure）
#
# 决策记录：.agents/notes/implemented/process/2026-10-16-make-and-structure-gate.md

set -uo pipefail

if ((BASH_VERSINFO[0] < 4)); then
  printf '结构校验需要 Bash 4 或更高版本（当前 %s），请使用支持 globstar/mapfile 的 Bash。\n' "$BASH_VERSION" >&2
  exit 2
fi

cd "$(dirname "$0")/.." || exit 2

fail=0
ok()  { printf 'ok    %s\n' "$1"; }
bad() { printf 'FAIL  %s\n' "$1"; fail=1; }

# ---------------------------------------------------------------- 1. 必需文件

REQUIRED_FILES="
LICENSE
NOTICE
README.md
README.zh-CN.md
AGENTS.md
Makefile
.gitignore
scripts/check-structure.sh
scripts/release.mjs
scripts/release.test.mjs
docs/release-process.md
docs/measurement-protocol.md
docs/protocol-v1.md
ios/README.md
ios/Package.swift
ios/project.yml
ios/Whale.xcodeproj/project.pbxproj
ios/Sources/RemoteKit/ProtocolV1.swift
ios/Tests/RemoteKitTests/EnvelopeTests.swift
android/README.md
android/settings.gradle.kts
android/app/build.gradle.kts
android/app/src/main/AndroidManifest.xml
android/app/src/main/java/dev/dsh/whale/core/BridgeClient.kt
android/app/src/main/java/dev/dsh/whale/session/SessionStore.kt
.agents/notes/README.md
"

for f in $REQUIRED_FILES; do
  if [ -f "$f" ]; then ok "$f"; else bad "缺少文件：$f"; fi
done

# ------------------------------------------------- 2. Agent Notes 的路径与格式

LIFECYCLE_RE='(proposed|implemented|rejected|archived)'
CLASS_RE='(feature|bug-fix|simplification|architecture|process|testing)'
NOTE_PATH_RE="^\.agents/notes/${LIFECYCLE_RE}/${CLASS_RE}/[0-9]{4}-[0-9]{2}-[0-9]{2}-[a-z0-9]+(-[a-z0-9]+)*\.md$"

notes=0
nl=$'\n'
shopt -s globstar nullglob
note_files=(.agents/notes/**/*.md)
for note in "${note_files[@]}"; do
  [[ $note == */README.md ]] && continue
  notes=$((notes + 1))

  if [[ ! $note =~ $NOTE_PATH_RE ]]; then
    bad "记录路径不符合 {lifecycle}/{class}/yyyy-mm-dd-topic-title.md：$note"
    continue
  fi
  relative=${note#.agents/notes/}
  life=${relative%%/*}

  mapfile -t -n 3 header < "$note"
  first=${header[0]-}
  second=${header[1]-}
  third=${header[2]-}
  # Windows CRLF 文件经 mapfile 读入后行尾仍带 \r，仅剥掉这三个字段末尾的单个 \r。
  first=${first%$'\r'}
  second=${second%$'\r'}
  third=${third%$'\r'}

  case "$first" in
    "# Agent Note: "*) ;;
    *) bad "首行应为 '# Agent Note: <title>'：$note" ;;
  esac
  if [ -n "$second" ]; then bad "第 2 行必须为空行：$note"; fi

  case "$life" in
    proposed)            want='Status: proposed' ;;
    implemented|archived) want='Status: implemented' ;;
    rejected)            want='Status: rejected — ' ;;
  esac
  if [ "$life" = "rejected" ]; then
    case "$third" in
      "$want"*) ;;
      *) bad "rejected 的 Status 行应为 'Status: rejected — <一句话理由>'：$note" ;;
    esac
  elif [ "$third" != "$want" ]; then
    bad "Status 行与生命周期目录不一致（应为 '$want'）：$note"
  fi

  content=$(<"$note")
  with_leading_nl=$nl"$content"
  [[ $with_leading_nl == *$nl"## Problem"* ]] || bad "正文缺 '## Problem'：$note"
  if [[ $with_leading_nl != *$nl"## Alternatives considered"* \
    && $content != *"agent-note-format: alternatives-not-recorded"* ]]; then
    bad "缺 '## Alternatives considered'（或 alternatives-not-recorded 占位注释）：$note"
  fi
done

ok "Agent Notes：已扫描 $notes 条记录（逐条判定见上方 FAIL 行）"

# ---------------------------------------------------------- 3. 文档相对链接

links=0
broken_links=0
check_links() {
  local file="$1" dir line link target link_re
  link_re='\]\(([^)]+)\)'
  if [[ $file == */* ]]; then dir=${file%/*}; else dir=.; fi
  while IFS= read -r line || [[ -n $line ]]; do
    while [[ $line =~ $link_re ]]; do
      link=${BASH_REMATCH[1]}
      line=${line#*"${BASH_REMATCH[0]}"}
      case "$link" in
        http://*|https://*|mailto:*|\#*) continue ;;
      esac
      target="${link%%#*}"
      [ -n "$target" ] || continue
      links=$((links + 1))
      if [ ! -e "$dir/$target" ]; then
        broken_links=$((broken_links + 1))
        bad "${file} 里的链接指向不存在的路径：${link}"
      fi
    done
  done < "$file"
}

doc_files=(README.md README.zh-CN.md AGENTS.md ios/README.md android/README.md .agents/notes/README.md docs/*.md)
for note in "${note_files[@]}"; do
  [[ $note == */README.md ]] || doc_files+=("$note")
done

for f in "${doc_files[@]}"; do
  [ -f "$f" ] && check_links "$f"
done

if [ "$broken_links" -eq 0 ]; then
  ok "手写文档相对链接 $links 条，全部指向真实路径"
else
  bad "手写文档相对链接 $links 条，其中 $broken_links 条指向不存在的路径"
fi

# ---------------------------------------------------------------------- 结论

if [ "$fail" -eq 0 ]; then
  echo "结构校验通过"
else
  echo "结构校验失败：见上方 FAIL 行"
fi
exit "$fail"
