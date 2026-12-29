#!/usr/bin/env bash
# 预下载 Robolectric 测试所需的 android-all-instrumented jar 并校验 SHA-512。
# 避免 Robolectric 在测试进程内直连 repo.maven.apache.org 遭遇 HTTP 429 限流而整批失败。
#
# 用法：
#   bash android/tools/fetch-robolectric-deps.sh
# 可通过环境变量覆盖：
#   ROBOLECTRIC_DEPENDENCY_DIR  离线 jar 存放目录（默认 $RUNNER_TEMP 或系统临时目录下）
#   ROBOLECTRIC_SDK_VERSIONS    空格分隔的 Robolectric SDK 版本列表
#                               （默认 "14-robolectric-10818077-i7 15-robolectric-12650502-i7"；
#                                @Config(sdk=[34]) 用 34，而 targetSdk=35 加载 App 包还需 35）
# 在 GitHub Actions 中会自动把 ROBOLECTRIC_DEPENDENCY_DIR 写入 $GITHUB_ENV 供后续步骤使用。

set -euo pipefail

versions="${ROBOLECTRIC_SDK_VERSIONS:-14-robolectric-10818077-i7 15-robolectric-12650502-i7}"
deps_dir="${ROBOLECTRIC_DEPENDENCY_DIR:-${RUNNER_TEMP:-/tmp}/robolectric-deps}"
mkdir -p "$deps_dir"
deps_dir="$(cd "$deps_dir" && pwd)"

# 优先使用 Google Cloud Storage 上的 Maven Central 官方镜像（不受 repo.maven.apache.org 对 GitHub 出口 IP 的 429 限流），
# 失败时再回退 Maven Central 原站，每个地址内部再由 curl 自带重试覆盖瞬时 429/5xx。
mirrors=("https://maven-central.storage-download.googleapis.com/maven2" "https://repo.maven.apache.org/maven2")

fetch() {
  local out="$1" path="$2" base
  for base in "${mirrors[@]}" "${mirrors[@]}"; do
    if curl -fsSL --connect-timeout 20 --max-time 600 --retry 5 --retry-delay 5 --retry-all-errors -o "$out" "$base/$path"; then
      return 0
    fi
    echo "下载 $path 未成功（$base），切换镜像重试..." >&2
  done
  return 1
}

sha512_of() {
  if command -v sha512sum >/dev/null 2>&1; then
    sha512sum "$1" | cut -d' ' -f1
  else
    shasum -a 512 "$1" | cut -d' ' -f1
  fi
}

for version in $versions; do
  artifact="android-all-instrumented-${version}.jar"
  dest="$deps_dir/$artifact"
  rel="org/robolectric/android-all-instrumented/${version}/${artifact}"
  fetch "$dest" "$rel"
  fetch "$dest.sha512" "$rel.sha512"
  expected="$(tr -d '[:space:]' < "$dest.sha512" | tr 'A-F' 'a-f')"
  actual="$(sha512_of "$dest")"
  if [ "${#expected}" -ne 128 ] || [ "$expected" != "$actual" ]; then
    echo "::error::Robolectric $artifact SHA-512 校验失败（expected=$expected actual=$actual）" >&2
    rm -f "$dest"
    exit 1
  fi
  rm -f "$dest.sha512"
  echo "Robolectric 离线 SDK jar 就绪：$dest"
done
if [ -n "${GITHUB_ENV:-}" ]; then
  echo "ROBOLECTRIC_DEPENDENCY_DIR=$deps_dir" >> "$GITHUB_ENV"
fi
