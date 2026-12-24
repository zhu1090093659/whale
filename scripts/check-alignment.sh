#!/usr/bin/env bash
#
# 对齐守卫：`.firstTextBaseline` 行里的非文本图形必须挂 `.dsOpticalMark`。
#
# 规则（脚本只看这三条，判据写在这里，别处不重复）：
#   1. 扫 ios/App/*.swift。凡出现 HStack( ... alignment: .firstTextBaseline
#      的地方，从那个 HStack( 起按括号/花括号配平，得到这一块的完整范围：参数表加上
#      紧随的尾随闭包。alignment 写在 HStack( 的下一行也算同一块（多行写法）。
#   2. 块内出现下列任一图形构造：DSGlyph( / ProgressView( / RunStateDot( /
#      DSStatusDot( / RoundedRectangle( —— 就要求同一块内出现 `.dsOpticalMark(`。
#   3. 缺了就 exit 1，逐块打印 "文件:行"（行号是那一块 HStack 的起始行），最后给总数。
#
# 口径说明：
#   * 行内注释在匹配前去掉（`https://` 这类双斜杠不算注释），注释里提到构造名不算使用。
#   * 嵌套的 HStack 各自开块：块的范围按花括号配平算，所以内层块的判定不被外层顶替。
#   * 图形来自计算属性（例如 `icon`）而不是字面构造时，脚本看不见它。这类块要人读
#     代码补 `.dsOpticalMark`，脚本只兜得住字面写法。
#
# 白名单：确实不是图形语义、不该挂光学出口的地方，逐条列 "文件:行|理由"，一条一行。
# 不许通配、不许按目录放宽。当前为空：所有命中都该靠迁移解决，不靠豁免。
#
# 用法：bash scripts/check-alignment.sh   （或 make alignment / make check）

set -uo pipefail

cd "${0%/*}/.." || exit 2

APP_DIR=ios/App
MARKERS='DSGlyph[(]|ProgressView[(]|RunStateDot[(]|DSStatusDot[(]|RoundedRectangle[(]'
EXIT_CALL='[.]dsOpticalMark[(]'
ALIGN='alignment:[[:space:]]*[.][[:space:]]*firstTextBaseline'

WHITELIST=(
  # "ios/App/Example.swift:94|理由：这一行的图形是列分隔线，不参与文字行"
)

is_whitelisted() {
  local key="${1}" entry
  for entry in "${WHITELIST[@]:-}"; do
    [ -n "${entry}" ] || continue
    [ "${entry%%|*}" = "${key}" ] && return 0
  done
  return 1
}

raw=$(mktemp) || exit 2
trap 'rm -f "$raw"' EXIT

for file in "$APP_DIR"/*.swift; do
  [ -f "$file" ] || continue
  awk -v file="$file" -v markers="$MARKERS" -v exitcall="$EXIT_CALL" -v align="$ALIGN" '
    # 行内注释：从双斜杠切到行尾，但 :// 里的双斜杠不是注释。
    function strip(s,   i, off) {
      off = 1
      while ((i = index(substr(s, off), "//")) > 0) {
        i = off + i - 1
        if (i == 1 || substr(s, i - 1, 1) != ":") return substr(s, 1, i - 1)
        off = i + 2
      }
      return s
    }
    function push(isHStack, closer) {
      depth++
      kind[depth] = isHStack ? "HStack" : ""
      closing[depth] = closer
      startAt[depth] = NR
      hasAlign[depth] = (isHStack && la) ? 1 : 0
      hasMark[depth] = lm ? 1 : 0
      hasExit[depth] = le ? 1 : 0
    }
    function report(frame) {
      if (kind[frame] == "HStack" && hasAlign[frame] && hasMark[frame] && !hasExit[frame])
        printf "%s\t%d\n", file, startAt[frame]
    }
    # 参数表后面紧跟尾随闭包时，这一块的正文在那个闭包里：HStack 的右括号不结束
    # 块，跟着的 { 也不另开一块，两者接起来才算完。
    function feed(s,   i, c, rest) {
      for (i = 1; i <= length(s); i++) {
        c = substr(s, i, 1)
        if (c == "(") push(substr(s, i - 6, 6) == "HStack", ")")
        else if (c == "{") {
          if (depth > 0 && awaits[depth]) awaits[depth] = 0
          else push("", "}")
        } else if (c == ")" || c == "}") {
          if (depth > 0 && closing[depth] == c) {
            if (kind[depth] == "HStack" && c == ")") {
              rest = substr(s, i + 1)
              sub(/^[[:space:]]+/, "", rest)
              if (substr(rest, 1, 1) == "{") {
                closing[depth] = "}"
                awaits[depth] = 1
                continue
              }
            }
            report(depth)
            depth--
          }
        }
      }
    }
    {
      code = strip($0)
      lm = (code ~ markers)
      le = (code ~ exitcall)
      la = (code ~ align)
      for (k = 1; k <= depth; k++) {
        if (lm) hasMark[k] = 1
        if (le) hasExit[k] = 1
      }
      feed(code)
    }
  ' "$file" >>"$raw" || { printf 'FAIL  对齐守卫跑不动：%s\n' "$file" >&2; exit 2; }
done

violations=0
while IFS=$'\t' read -r file line; do
  [ -n "${file:-}" ] || continue
  if is_whitelisted "$file:$line"; then
    printf 'skip  %s:%s（白名单）\n' "$file" "$line"
    continue
  fi
  printf 'FAIL  %s:%s\n' "$file" "$line"
  violations=$((violations + 1))
done <"$raw"

if [ "$violations" -ne 0 ]; then
  printf '\n对齐守卫：%d 处第一基线块里有非文本图形，缺光学出口\n' "$violations"
  exit 1
fi

printf 'ok    对齐守卫：没有缺光学出口的第一基线块\n'
