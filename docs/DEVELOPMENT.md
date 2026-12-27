# Whale 开发指南 · 工具链、构建、验证与门禁

<p align="center">
  <strong>从拉下仓库到通过检查所需的全部步骤</strong><br>
  <em>统一 Makefile 入口 · iOS 与 Android 构建 · 真机验证 · Go 服务端 · 提交规则</em>
</p>

本文面向参与 Whale 开发的人，说明仓库怎么分、环境怎么装、改动怎么验证。Whale 是 DeepSeek Harness (DSH) 的手机遥控客户端，宿主侧的桥接插件在 `dsh-web` 仓库。

- **各部分独立：** iOS、Android 和 Go 服务端互不依赖，只改一处时只需装那一处的工具链。
- **离线检查优先：** `make check` 不联网、不需要设备，是提交前的最低要求。
- **没有证据就写未证明：** 真机上没验证过的行为，在文档和汇报里如实标注。

<div align="center">

[仓库组成](#1-仓库组成) · [环境](#2-开发环境) · [iOS](#3-ios) · [Android](#4-android) · [真机验证](#5-真机验证) · [服务端](#6-服务端) · [门禁与提交](#7-门禁与提交规则)

</div>

## 1. 仓库组成

| 目录 | 内容 | 边界 |
| --- | --- | --- |
| `ios/` | SwiftUI App、`RemoteKit` 包、小组件与分享扩展 | 不链接 Tailscale、VPN 或其他传输框架 |
| `android/` | Kotlin 与 Compose 客户端 | 同上；沿用冻结路径 `/ios/v1` |
| `Server/` | Go 账号与中继服务、SQLite 迁移 | 可选；直连配对不需要 |
| `formal/` | TLA+ 与 Z3 模型 | 用 `bash formal/run.sh` 复跑 |
| `scripts/` | 离线门禁、协议探针、测量与真机辅助脚本 | 由 Makefile 调用 |
| `discord/` | 社区运维工具 | 客户端不依赖它 |

### 1.1 任务入口

所有常用任务都从根目录的 Makefile 进入，`make help` 会列出它们。

| 命令 | 作用 | 需要 |
| --- | --- | --- |
| `make check` | 依次执行 `structure`、`test`、`alignment`、`release-test`（全部离线） | macOS 与 Xcode、Node.js |
| `make release-test` | 发版脚本与 Android 版本脚本的离线单测 | Node.js |
| `make release-*` | 统一发版入口（体检、iOS 升号、快照、iOS 上传、只读状态、回合 `dev`），规则见 [release-process.md](release-process.md) | 见各目标说明 |
| `make structure` | 检查必需文件、决策记录格式与文档相对链接 | Bash |
| `make test` | `RemoteKit` 单元测试，不联网 | macOS 与 Xcode |
| `make alignment` | 检查 `.firstTextBaseline` 行里的图形是否挂了 `dsOpticalMark` | Bash |
| `make android-test` | Android 单元测试与界面渲染 | JDK 17、Android SDK 35 |
| `make android-build` | 构建 Android 调试包 | JDK 17、Android SDK 35 |
| `make probe` | 对运行中的宿主做协议探针 | Node.js、本机 DSH 宿主 |
| `make probe-relay` | 测量协议往返，输出中位数与 p90 | Node.js、可用的 origin |
| `make bench` | `RemoteKitBench` 的 release 基准 | macOS 与 Xcode |
| `make measure-device` | 构建并安装到 iPhone 17，抓日志出测量卡 | 已配对的真机 |

## 2. 开发环境

| 工具 | 版本 | 用于 |
| --- | --- | --- |
| Xcode | 27.1，含 iOS 26.0+ SDK 与 Swift 6 | iOS 与 `make check` |
| XcodeGen | 2.45.3 及以上 | 仅在修改 `ios/project.yml` 后重新生成工程 |
| JDK / Android SDK | 17 / 35 | Android |
| Go | 1.23 及以上 | 服务端 |
| Node.js | 20 及以上；`discord/` 用 26 | 探针脚本与社区工具 |
| Python | 3.10 及以上 | 测量卡解析与脚本 |

操作 Cloudflare 时用全局安装的 `cf`（`npm i -g cf@latest`），不要用 `wrangler`。安装时必须带 `@latest`，否则可能装到缺少 `migrate` 与 `dev` 子命令的旧版本。

## 3. iOS

完整的构建、签名和测量步骤在 [`ios/README.md`](../ios/README.md)。这里只列必须遵守的规则。

- **工程由 `project.yml` 生成：** 不要在 Xcode 里直接改 Target、能力或构建设置。先改 `ios/project.yml`，再运行 `cd ios && xcodegen generate`。
- **模拟器构建必须签名：** 加上 `CODE_SIGNING_ALLOWED=NO` 后，App 会失去读取 Keychain 的权限，配对凭据无法保存。
- **每条通道用自己的派生目录：** 手动构建用 `build/dd-foundation`，`make measure-device` 用 `build/dd-measure`，发版归档（`make release-ios-upload`）用 `build/dd-release`，避免通道互相覆盖。
- **App Group 需要手动注册一次：** `xcodebuild` 不会替你创建，见 [Register the App Group](../ios/README.md#register-the-app-group)。

只检查能否编译时，不需要 Apple 账号：

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale \
  -sdk iphoneos -destination 'generic/platform=iOS' -configuration Debug \
  CODE_SIGNING_ALLOWED=NO build
```

## 4. Android

```sh
cd android
./gradlew testDebugUnitTest lintDebug assembleDebug
```

- **界面改动要看图：** `ScreenRenderTest` 把主要页面渲染到 `android/app/build/ui-shots/`，深浅两套都要检查。测试只能发现页面渲染失败或空白，发现不了版面问题。
- **使用共用组件：** 新界面用 `ui/components/` 与 `WhaleTheme`，不要直接写 Material 按钮、输入框或颜色值。
- **文案放进资源：** 英文与简体中文的键必须成对，`LocalizationResourcesTest` 会检查。
- **推送触发有路径过滤：** 推送到远端 `main` 且改动了 `android/` 或 `.github/workflows/android.yml` 时，CI 会发布一个签名的预发布包（纯 iOS/文档变更不会自动触发），细节见 [Releases](../android/README.md#releases)；正式发版请走 [release-process.md](release-process.md) 的统一流程（含防双发规则）。

## 5. 真机验证

iOS 只在一台 iPhone 17 上验收，UDID 为 `00008150-001C225C3EBB401C`，屏宽 402pt，全程无线调试。

```sh
xcrun devicectl device install app --device 00008150-001C225C3EBB401C.coredevice.local <Whale.app>
xcrun devicectl device process launch --console --device 00008150-001C225C3EBB401C.coredevice.local dev.dsh.Whale
xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C.coredevice.local --destination shot.png
```

- **不新建模拟器：** 验收机上没有 iPhone 模拟器，也不下载运行时。折叠屏、大宽屏和 375pt 窄屏无法在这台设备上证明时，标为「未证明」。
- **`unavailable` 不等于断线：** 拔掉数据线后 `devicectl list devices` 可能显示 `unavailable`，但 `.coredevice.local` 的无线安装和截图通常仍可用。
- **Android 尚无验收设备：** 现有依据只有单测、Lint 和渲染图，不能写成已验收。

原始日志与截图放在本机的 `docs/evidence/`，不进版本库。文档里提到它们时写反引号路径，不要写成链接。

## 6. 服务端

端点与环境变量见 [`Server/go/README.md`](../Server/go/README.md)，线上位置、管理页与安全模型见 [`Server/README.md`](../Server/README.md)。

```sh
cd Server/go
go vet ./...
go test ./...
PORT=18787 DATABASE_PATH=/tmp/account.db APPLE_BUNDLE_ID=dev.dsh.Whale go run ./cmd/accountservice
```

测试使用真实 HTTP 监听和临时 SQLite，不需要 Docker 或外部数据库。服务启动时自动执行未应用的迁移。

### 6.1 自行部署示例

先构建静态二进制：

```sh
cd Server/go
CGO_ENABLED=0 go build -trimpath -o account-service ./cmd/accountservice
```

systemd 单元，路径按你的环境调整：

```ini
[Unit]
Description=Whale Account & Push Service
After=network.target

[Service]
Type=simple
User=whale
Group=whale
WorkingDirectory=/opt/whale/account
EnvironmentFile=/etc/whale/account.env
ExecStart=/opt/whale/account/account-service
Restart=always
RestartSec=5s
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
```

nginx 终止 TLS 后转发到本机。`/internal/` 只供同机的中继调用，不能暴露到公网：

```nginx
server {
    listen 443 ssl http2;
    server_name account.example.com;

    ssl_certificate /etc/letsencrypt/live/account.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/account.example.com/privkey.pem;

    client_max_body_size 1m;

    location /internal/ { return 404; }

    location / {
        proxy_pass http://127.0.0.1:18787;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

部署产物要带上 `Server/migrations/` 与 `docs/legal/`，或用 `MIGRATIONS_DIR`、`LEGAL_DIR` 指明位置。凭据只写在环境文件里，不进仓库、提交记录或文档。

## 7. 门禁与提交规则

### 7.1 提交前检查

| 改动范围 | 需要通过 |
| --- | --- |
| 任何改动 | `make check` |
| `android/` | `make android-test`，界面改动再看渲染图 |
| `Server/go/` | 在该目录运行 `go vet ./...` 与 `go test ./...` |
| `discord/` | `node --test discord/test/ discord/bot/test/` |
| 仅文档 | `make structure` |

### 7.2 决策记录

非平凡的改动要在同一次提交里新增或更新 `.agents/notes/` 下的记录，说明为什么这样做、放弃了什么。路径格式为 `{lifecycle}/{class}/yyyy-mm-dd-topic-title.md`，完整规则见 [`.agents/notes/README.md`](../.agents/notes/README.md)。

### 7.3 Git

- 按路径暂存文件，不用 `git add -A`。
- 未经授权，不执行 `git reset --hard`、`git clean`、`git checkout .` 等不可恢复的命令。
- 本地提交不代表可以推送，推送到公开仓库前须当次获得授权。公开仓只接受 `public-main` 快照分支，做法见 [`AGENTS.md`](../AGENTS.md)。
- 提交信息、代码注释和文档都不使用表情符号。
- 不提交凭据、签名密钥、配对令牌、`google-services.json` 或 `docs/evidence/`。

### 7.4 发版

统一发版只按 [release-process.md](release-process.md) 执行：`dev` 日常集成 → 合入本地 `main` 发版 → 发后本地回合 `dev`；默认双端到 TestFlight 内部组可装与 GitHub pre-release。推送与上传前必须用一张汇总确认卡取得当次授权。
