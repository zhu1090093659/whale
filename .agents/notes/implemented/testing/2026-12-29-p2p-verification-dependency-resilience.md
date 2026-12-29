# Agent Note: P2P verification 消除外部依赖下载抖动

Status: implemented

## Problem

`origin/main` 在 `4a306a7` 上的 `P2P verification` 失败，两个失败 job 都不是业务断言或编译错误：

- `ios` job 的 `swift test --no-parallel` 已通过，`xcodebuild` 在 `Resolve Package Graph` 并发拉取 4 个 GitHub 远程包时失败退出（exit 74）：`git -C .../Caches/org.swift.swiftpm/repositories/iconoir-swift-4d4747f4 config --get remote.origin.url` 报 `No such file or directory`。根因是 `xcodebuild` 与 SwiftPM 共享的默认裸仓库缓存目录（`~/Library/Caches/org.swift.swiftpm/repositories`）在并行 fetch / GC 清理时互相删目录。
- `android` job 共 121 处失败块，全部为 `Failed to fetch maven artifact org.robolectric:android-all-instrumented:14-robolectric-10818077-i7`，底层 `Caused by` 是 `java.io.IOException: Server returned HTTP response code: 429 for URL: https://repo.maven.apache.org/...jar`。Robolectric 4.14.1 在测试 JVM 内用 `HttpURLConnection` 直连 `robolectric.dependency.repo.url` 下载运行时 jar（约 130 MB），不走 Gradle 依赖缓存与重试，`setup-gradle` 也不缓存该目录；GitHub 共享出口 IP 被 Maven Central 限流后整批 Robolectric 用例同时失败。同提交的 `android.yml` 只是恰好分到未触发 429 的 Runner 才侥幸通过。

## Decision

1. **iOS `xcodebuild` 包解析与共享缓存隔离，先带重试预解析再离线构建。** 在 [p2p-verification.yml](../../../../.github/workflows/p2p-verification.yml) 的 `ios` 与 `ios-fallback` 中，先用 `-clonedSourcePackagesDirPath "$RUNNER_TEMP/SourcePackages" -disablePackageRepositoryCache -onlyUsePackageVersionsFromResolvedFile` 执行 `xcodebuild -resolvePackageDependencies`（最多 3 次重试，每次失败清空该临时目录）；随后构建步骤复用同一 `SourcePackages` 并加 `-disableAutomaticPackageResolution`，构建阶段不再访问网络或共享裸仓库缓存。`Package.resolved` 已锁定四个包版本，本机实测该组合构建成功且不修改工作区文件。
2. **Robolectric SDK jar 改为 CI 预下载 + 测试离线读取。** 新增 [fetch-robolectric-deps.sh](../../../../android/tools/fetch-robolectric-deps.sh)：默认下载 `14-robolectric-10818077-i7` 与 `15-robolectric-12650502-i7` 两个 `android-all-instrumented` jar（首轮离线验证发现 `@Config(sdk = [34])` 的测试体在 SDK 34 沙箱运行，但 `targetSdk = 35` 加载 App 包资源时 `loadAppPackage` 还会读取 SDK 35 框架 jar；离线模式前一轮只预取 14 导致 120 处 `Path is not a file` 缺 15 jar）。下载优先走 Google Cloud Storage 的 Maven Central 官方镜像（失败回退 `repo.maven.apache.org`，带 `curl --retry`），逐个做 `.sha512` 强制 SHA-512 校验后写入 `ROBOLECTRIC_DEPENDENCY_DIR` 和 `$GITHUB_ENV`。在 [build.gradle.kts](../../../../android/app/build.gradle.kts) 中仅当环境变量 `ROBOLECTRIC_DEPENDENCY_DIR` 存在时把它传给 `robolectric.dependency.dir`（未设置时本地开发行为完全不变）。按上游 4.14.1 源码，`robolectric.dependency.dir` 非空即触发 `LocalDependencyResolver`，测试阶段不再发任何 Maven HTTP 请求。[android.yml](../../../../.github/workflows/android.yml) 的 `check` 同步接入，避免发布门禁踩同一个 429。
3. **验证边界。** 本机 Mac 只运行 iOS 测试、iOS 构建与 shell 脚本自测，不运行 Android Gradle 构建或单测；Android 改动由 GitHub Actions 实际运行验证。

## Alternatives considered

- **只给 `xcodebuild` 失败加重跑或重跑整个 job**：共享裸仓库缓存竞争在慢速网络或大并发下会反复出现，重跑不治本；隔离 `SourcePackages` 并关掉 `disablePackageRepositoryCache` 后从根上绕开共享目录。
- **只把 `robolectric.dependency.repo.url` 改成镜像地址**：虽然能绕开 Maven Central 的 429，但 Robolectric 自带 `HttpURLConnection` 下载仍无重试，遇到任何瞬时网络中断仍会整批失败；预下载 + SHA-512 + 离线目录同时覆盖限流与瞬时断网。
- **在 `build.gradle.kts` 里无条件默认开启离线 jar 目录**：会要求所有本地开发者先手工下载 jar 才能跑测试，侵入外部协作者工作流；只在 CI 通过环境变量显式开启。

## Consequences

- `P2P verification` 与 `Android` 工作流的 iOS 包解析和 Android Robolectric 测试都不再依赖 Runner 共享缓存目录状态或测试进程内的裸 `HttpURLConnection` 下载。
- 每次 CI 冷启动多两次 GCS 下载（合计约 300 MB，GitHub 内网出口到 GCS 通常十余秒），换取测试阶段完全离线；若后续改 `targetSdk` 或新增 `@Config(sdk = ...)` 引用其它 SDK，需在 `ROBOLECTRIC_SDK_VERSIONS` 同步补上对应 jar 版本。`Package.resolved` 版本变更时 `-onlyUsePackageVersionsFromResolvedFile` 保证严格按锁定版本解析，解析结果变动会被显式暴露而非静默升级。
