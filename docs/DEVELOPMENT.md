# DSH Remote (Whale) 构建与开发验证指南

本指南系统阐述 DSH Remote (Whale) 工程的整体拓扑、开发环境前置依赖、iOS 原生客户端与 Go 账号服务构建流水线、双轨设备验证调试体系，以及本仓严格的研发规范与质量门禁。宝宝在进行日常开发、构建打包、多设备调试验收与生产部署时，应严格遵循本指南所列规范与指令。

---

## 1. 工程定位与全局拓扑

本仓库并非单一庞大的单体应用，而是由三个职责明确、物理隔离且依赖解耦的核心工程模块组成。开发者必须时刻保持清晰的模块边界意识，禁止跨层引入非必要的系统框架与运行时。

```text
+----------------------------------------------------------------------------------------------------+
|                                    Repository Topology Overview                                    |
|                                                                                                    |
|  [ 根包: 锁屏测量仪 ]              [ Remote/: Protocol v1 遥控器 ]      [ Server/go: 账号与中继服务 ] |
|  - Package.swift                 - Remote/Package.swift (RemoteKit) - cmd/accountservice           |
|  - TailscaleMeasure.xcodeproj    - Remote/project.yml -> Whale.proj - migrations/ (SQLite)         |
|  - 链接 Go Tailscale 运行时      - 零 Tailscale / 纯 WebSocket      - 纯标准库 net/http            |
|  - 产物体积约 23 MB              - 产物体积约 2.2 MB                - CGO_ENABLED=0 无 CGO 依赖    |
|  - 测量锁屏恢复真实 TCP dial     - 控制会话、审批、看板             - 鉴权/订阅/推送/配对库/断言   |
+----------------------------------------------------------------------------------------------------+
                                                  |
                                                  v
                                     [ 统一任务入口: Makefile ]
                                     - make help / make check / make test ...
```

### 1.1 三大工程组件与物理边界

1. **根包 (Package.swift / TailscaleMeasure.xcodeproj)**
   - **核心职责**：锁屏测量仪，用于定量测量 iOS 设备在锁屏挂起切入后台约 30 秒后再回到前台时，tailnet 数据面连接是否断开以及恢复可用所需的精确耗时。
   - **技术构成**：包含 `Sources/MeasureKit/` 测量探测内核以及 `Sources/TailscaleLinkSmoke/` macOS 链接冒烟工具。
   - **依赖约束**：链接 Tailscale 官方 Go 运行时二进制框架 (`CTailscale.xcframework`，大小约 79 MB)。其最终打包体积约 23 MB。测量结论必须在真实物理设备上采集，判据为真实 TCP dial 成功，严禁以控制面 `Running` 状态代指可用性。

2. **原生遥控客户端 (Remote/ / Whale.xcodeproj)**
   - **核心职责**：Protocol v1 原生 iOS 遥控器与组件库 (`RemoteKit`)，通过长连接直接驱动 Mac 上的 DSH 宿主智能体环境。
   - **技术构成**：基于纯原生 SwiftUI 构建，依赖内部 Swift Package `RemoteKit` 处理协议帧编解码、会话状态流管理、审批流转、任务看板投影与微前端卡片呈现。
   - **依赖边界 (核心红线)**：**绝不链接 Tailscale 或任何重型网络传输框架**。Whale 客户端底层基于系统原生的 `URLSessionWebSocketTask` 实现，属于纯协议消费者与显示控制器。客户端无须编译重型运行时，打包后体积控制在 2.2 MB 左右，启动迅速且内存占用极低。

3. **账号与中继服务端 (Server/go)**
   - **核心职责**：集中处理全局用户身份认证 (Sign in with Apple / GitHub OAuth)、StoreKit 2 与 App Store Server API 订阅凭据裁决、APNs 推送通知集中代发、端到端加密云端配对库 (Cloud Pairing Vault) 零知识存储，以及面向 Team Hub 的 ES256 短期身份断言签发。
   - **技术构成**：基于 Go 1.23+ 标准库 `net/http` 编写，纯 Go SQLite 驱动 (`modernc.org/sqlite`)，无任何外部 Web 框架或 CGO 依赖，独立编译为单个静态二进制。

### 1.2 统一任务入口 Makefile

本仓库采用根目录 `Makefile` 作为所有工程任务与自动化流水线的唯一聚合入口。每条命令均封装底层原生工具，不引入冗余的中间构建系统。宝宝可以通过 `make help` 查看所有支持的自动化任务：

| 目标 (Target) | 核心功能与前置条件 | 典型应用场景 |
|---|---|---|
| `make help` | 读取 Makefile 目标头注释并格式化输出帮助清单 | 查看全部可用任务速查 |
| `make deps` | 解析根包依赖并下载 `CTailscale.xcframework` (命中缓存则跳过) | 首次环境准备或依赖更新 |
| `make build` | 构建 macOS 侧产物：MeasureKit 与链接冒烟工具 | 验证本地 Swift 工具链与测量内核编译 |
| `make test` | 运行 `ios/RemoteKitTests` 离线单测套件 (无网络、无设备依赖) | 提交前验证协议核心编解码与状态机 |
| `make smoke` | 运行 macOS 链接冒烟工具，真实调用 CTailscale 证明 Go 运行时正确嵌入 | 验证 Tailscale 二进制框架符号导出 |
| `make structure` | 执行 `scripts/check-structure.sh` 校验必需文件、相对链接与 Agent Notes | 提交前校验文档与目录完整性 |
| `make alignment` | 执行 `scripts/check-alignment.sh` 确保排版基线对齐守卫合规 | UI 组件视觉规范静态检查 |
| `make check` | 聚合本地质量门禁：依次执行 `structure` + `test` + `alignment` | 提交前必跑的无设备离线综合校验 |
| `make probe` | 运行 `scripts/ios-probe.mjs` 对本地宿主执行 loopback 配对及协议探针 | 验证宿主 Remote Bridge 联通性 |
| `make probe-relay`| 运行 `scripts/probe-relay.mjs` 对指定中继采样延迟，输出中位数与 p90 | 网络中继传输性能评估 |
| `make bench` | 编译并运行 Release 模式下的 `RemoteKitBench` 基准测试 | 评估四条核心用户路径的 CPU 与内存性能 |
| `make bench-ui` | 在指定设备上执行 UI 帧时间与动画流畅度性能评测 (需提供宿主参数) | UI 流畅度与高频渲染帧率评测 |
| `make measure-device` | 构建、签名并安装 Debug 测量仪 App 至真机，抓取控制台并生成测量卡片 | 自动化测量锁屏数据面存活指标 |

---

## 2. 开发环境与前置依赖基线

### 2.1 基础系统与工具链版本

参与本仓库开发的主机必须满足以下基础环境配置基线：

- **操作系统**：macOS Sequoia 15.0 及以上版本。
- **IDE 与 SDK**：Xcode 27.0 及以上版本，必须安装 iOS 26.0+ SDK（针对 iPhone 17 真机调试）；如需进行折叠屏适配验证，必须安装 Xcode 27.1 与 iOS 27.1 Simulator Runtime。
- **Swift 编译器**：Swift 6.0 及以上版本（随 Xcode 27 工具链附带），全面启用 Strict Concurrency 检查。
- **Go 语言环境**：Go 1.23.0 及以上版本（用于编译与测试 `Server/go`）。
- **工程生成器**：XcodeGen 2.45.3 及以上版本（用于通过 `ios/project.yml` 声明式生成 iOS 工程）。
- **脚本辅助运行时**：
  - Node.js 20.0+（用于运行 `scripts/*.mjs` 自动化探针）。
  - Python 3.10+（用于解析 `.plist` 描述文件与 JSON 启动参数拼接）。

### 2.2 Cloudflare CLI 管理规范

在涉及 Serverless 迁移、边缘配置同步或 Cloudflare 服务交互时，本工作机已建立严格的工具链管控规则：

- **仅使用全局 cf 工具**：机器已全局安装 `cf` 命令（安装命令为 `npm i -g cf@latest`）。
- **严禁使用 wrangler**：原 `wrangler` 工具已于 2026-10-23 从本机彻底移除并卸载。所有边缘开发与部署指令禁止调用 `wrangler`。
- **安装版本防坑提示**：若重新安装 `cf`，必须指定 `npm i -g cf@latest`。若误执行 `npm i -g cf`，可能拉取到 0.15.0 老版本，该版本缺失 `migrate` 与 `dev` 子命令，会导致脚本执行失败。

---

## 3. iOS 原生客户端 (Whale) 构建流水线

### 3.1 工程文件生成与 XcodeGen 规范

本仓库对 iOS 原生工程采用严格的声明式管理方案：

- **唯一事实来源**：`ios/project.yml` 是 `Whale.xcodeproj` 的唯一权威定义来源。
- **严禁手动修改 pbxproj**：禁止在 Xcode 图形界面中直接修改 Target 依赖、Bundle Identifier、Capabilities 或 Build Settings；任何改动必须先修改 `ios/project.yml`，再重新生成工程。
- **生成工程指令**：
  ```sh
  cd ios && xcodegen generate
  ```
- **SystemCapabilities 自动注入机制**：
  Xcode 在项目生成后会将部分系统能力记录在 `TargetAttributes.SystemCapabilities` 中，而 XcodeGen 原生语法无法直接描述这部分字典。`ios/project.yml` 中配置了 `options.postGenCommand`，会在工程文件生成完毕后自动执行属性回填，确保 Push Notifications 与 App Groups 能力在工程重建后依然完整保留。

### 3.2 模拟器构建 (iphonesimulator)

当针对通用 iOS 模拟器进行编译排错或静态分析时，可直接通过 `xcodebuild` 构建模拟器产物：

```sh
xcodebuild -project Remote/Whale.xcodeproj -scheme Whale   -sdk iphonesimulator -destination 'generic/platform=iOS Simulator' build
```

**签名保留核心纪律**：
在编译模拟器目标时，**严禁添加 `CODE_SIGNING_ALLOWED=NO` 参数**！
由于 Whale 客户端依赖 App Entitlements 以及 Data Protection Keychain 存取配对凭据与本地安全标识，如果强行剥离签名，模拟器上的产物将丧失完整的安全特权声明，导致运行时在调用 Keychain 读取或保存配对数据时遭遇拒绝访问（OSStatus 错误）。

### 3.3 真机构建与独立 DerivedData 机制

针对真实物理设备（iPhone 17）构建 Debug 签名的可调试安装包：

```sh
xcodebuild -project Remote/Whale.xcodeproj -scheme Whale   -sdk iphoneos -destination 'generic/platform=iOS'   -configuration Debug -derivedDataPath build/DerivedDataSigned build
```

**DerivedData 隔离设计原则**：
Whale 工程为不同构建车道划分了相互独立的 `derivedDataPath`，防止产物交叉污染：
- 手工真机调试：默认输出至 `build/DerivedDataSigned`（或手动调试车道 `build/dd-foundation`）。
- Duo 模拟器车道：输出至 `build/dd-duo-signed`。
- 自动化测量车道：`make measure-device` 使用 `build/dd-measure`。

若多个构建任务共用同一派生数据目录，调试阶段用于探针的无签名临时文件可能覆盖即将推送到手机上的签名安装包，导致真机运行未经签名的废弃包。必须严格按车道使用独立路径。

### 3.4 证书体系、Profile 与 App Group 签名约束

Whale 客户端已正式集成系统级扩展（`PlugIns/WhaleWidgets.appex` 与 `PlugIns/WhaleShare.appex`），不再适用于通用通配符描述文件（Wildcard Provisioning Profile）。

1. **Team-Managed 签名参数**：
   真机自动签名必须显式附加如下构建参数：
   ```sh
   DEVELOPMENT_TEAM=P7595YVTRB CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates
   ```
2. **显式 App ID 列表**：
   Xcode 自动签名时会向 Apple 开发者中心注册并维护以下三个独立的 App ID：
   - `dev.dsh.Whale`：主应用，绑定 Push Notifications 与 App Groups。
   - `dev.dsh.Whale.WhaleWidgets`：桌面与锁屏小组件扩展，绑定 App Groups。
   - `dev.dsh.Whale.WhaleShare`：系统分享面板扩展，绑定 App Groups。
3. **一次性人侧前提 (App Group 注册)**：
   `xcodebuild` 可以自动创建 App ID 和签名 Profile，但无法自动在 Apple 开发者后台创建 App Group 标识符。
   如果首次在未配置的新团队构建出现 `com.apple.security.application-groups` 报错，需人工登录 Apple Developer Portal，在 Certificates, Identifiers & Profiles -> Identifiers -> App Groups 中注册 `group.dev.dsh.Whale`。

---

## 4. 双轨设备验证体系与调试指南 (极其重要)

本仓库在设备适配、人机工效与系统特性验证上执行严格的**双轨设备验证体系**。真机与折叠模拟器各司其职，互不替代。

```text
+----------------------------------------------------------------------------------------------------+
|                                    Dual-Track Verification Matrix                                  |
|                                                                                                    |
|  [ 轨一: 物理真机 iPhone 17 ]                    [ 轨二: 折叠模拟器 iPhone Duo ]                   |
|  - 设备标识: 00008150-001C225C3EBB401C           - 设备标识: 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477  |
|  - 屏幕规格: 402pt 宽度 (1206x2622 PNG)          - 运行环境: Xcode 27.1 + iOS 27.1 Runtime         |
|  - 独占职责:                                     - 独占职责:                                       |
|    * Secure Enclave P-256 硬件秘钥生成与签名       * 铰链姿态 (Closed / Partially Open / Open)      |
|    * 摄像头扫码与 AVFoundation 真实采集           * 双显示端口截图 (外屏 1398x2034, 内屏 2007x2853) |
|    * 本地网络 / 局域网权限系统弹窗                 * 宽屏分栏、大模型多面板并发并列呈现              |
|    * 物理单手触控工效与真实手势响应               * 自动化配对令牌引导与快速启动                    |
|                                                                                                    |
|  [ 核心红线 ]: 严禁擅自新建其他模拟器或运行时；不得为了 375pt 数据私自创建设备。                     |
+----------------------------------------------------------------------------------------------------+
```

### 4.1 双轨分工原则与调试纪律

- **严禁新建设备**：工程当前仅授权使用真机 iPhone 17 以及指定的 iPhone Duo 模拟器。严禁在未经用户明确授权的情况下执行 `xcrun simctl create`、`xcrun simctl clone`、`runtime add` 或通过 Xcode Device Hub 建立额外的虚拟设备。
- **真机窄屏留白原则**：真机物理宽度为 402pt，客观上无法直接输出 375pt 等经典小屏的像素级测试证据。对于此类窄屏适配，必须在验收文档中客观记录为「未证明」或向用户说明，绝不允许为了凑数而临时新建 375pt 模拟器。
- **无物理 Duo 前提**：由于市场上不存在物理 iPhone Duo 硬件，Xcode 27.1 + iOS 27.1 运行时下的 Duo 模拟器是折叠屏和双屏态适配的唯一法定渠道。

### 4.2 轨一：真机 iPhone 17 (UDID: 00008150-001C225C3EBB401C)

物理真机 iPhone 17 负责承载所有与真实硬件、系统安全隔离和传感器交互相关的验证工作。

#### 1. 安装构建产物
构建生成真机 App 后，使用 `xcrun devicectl` 进行应用安装：
```sh
xcrun devicectl device install app \
  --device 00008150-001C225C3EBB401C \
  Remote/build/DerivedDataSigned/Build/Products/Debug-iphoneos/Whale.app
```

#### 2. 控制台实时捕获启动
在物理设备上启动应用并附加控制台输出流，便于捕获启动白名单参数与底层日志：
```sh
xcrun devicectl device process launch \
  --console \
  --device 00008150-001C225C3EBB401C \
  dev.dsh.Whale
```

#### 3. 屏幕截图捕获
捕获当前物理设备的完整原生渲染画面（输出标准 1206x2622 像素的 24 位 PNG 图像）：
```sh
xcrun devicectl device capture screenshot \
  --device 00008150-001C225C3EBB401C \
  --destination shot.png
```

#### 4. UI 自动化测试执行
真机已常驻安装测试运行器 `dev.dsh.WhaleUITests.xctrunner`，无须重复安装运行器即可直接派发测试：
```sh
xcodebuild test \
  -destination 'platform=iOS,id=00008150-001C225C3EBB401C' \
  -project Remote/Whale.xcodeproj \
  -scheme Whale
```

*提示：由于 macOS 下 `TEST_RUNNER_*` 环境变量可能无法直接穿透至真机 runner，若需向用例注入测试参数，可参考根目录 `Makefile` 中的 `bench-ui` 做法，在执行前通过 Python `plistlib` 动态修改 `.xctestrun` 文件中的 `EnvironmentVariables` 字典。*

### 4.3 轨二：iPhone Duo 模拟器 (UDID: 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477)

iPhone Duo 模拟器专职用于多屏、大宽度自适应及折叠铰链姿态测试。

#### 1. 模拟器引导
在派发任何指令前，首先确保指定 UDID 的 Duo 模拟器已开机：
```sh
xcrun simctl boot 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477
```

#### 2. 独立派生目录编译与安装
构建适用于模拟器架构但保持签名的应用包：
```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale -sdk iphonesimulator \
  -destination 'id=7FF35C34-5E51-40DF-8A6D-A5B52CE8C477' -configuration Debug \
  -derivedDataPath build/dd-duo-signed build

xcrun simctl install 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477 \
  build/dd-duo-signed/Build/Products/Debug-iphonesimulator/Whale.app
```

#### 3. 自动化配对与参数化启动
为了免去在模拟器中手动输入或扫描 30 秒时效配对 Token 的繁琐操作，可利用本地宿主已开放的 loopback 端点直接获取 Token，并通过启动参数将宿主 Origin 与 Token 注入应用：
```sh
# 从本地宿主端口提取临时配对 Token
TOKEN=$(curl -s -H 'Host: 127.0.0.1:<PORT>' 'http://127.0.0.1:<PORT>/remote-bridge/pair/token' | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')

# 携带参数启动应用完成自动登录配对
xcrun simctl launch 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477 \
  dev.dsh.Whale \
  -WhaleOrigin ws://127.0.0.1:<PORT> \
  -WhaleBootstrapToken "$TOKEN"
```

#### 4. 铰链形态切换与多端口截图
- **铰链姿态模拟**：在 Xcode 菜单或 Device Hub 工具栏中，将 Duo 的物理姿态在 `Closed`（单外屏模式）、`Partially Open`（半折叠半展开状态）以及 `Open`（双屏完全展开大屏模式）之间切换。
- **显示端口枚举**：Duo 具备独立的双物理显示端口，通过以下指令列出活跃的显示端口 UUID：
  ```sh
  xcrun simctl io 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477 enumerate
  ```
- **指定端口定向截图**：
  ```sh
  xcrun simctl io 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477 screenshot --display=<display-uuid> out.png
  ```
  - 外屏端口：分辨率通常为 1398x2034 像素。
  - 内屏端口：分辨率通常为 2007x2853 像素（完全展开时为 2853x2007 像素）。
  - *黑屏降级对策*：若在特定姿态下内屏端口截出全黑图像，可直接使用 Device Hub 窗口右上角的全局 Screenshot 按钮，该操作会将当前完整渲染视口直接保存至桌面。

---

## 5. Go 账号与中继服务端 (Server/go) 开发与运维

### 5.1 服务端架构与核心职责

`Server/go` 是完全基于标准库打造的高吞吐、轻量级服务端：

- **源码结构**：
  - `cmd/accountservice/main.go`：服务入口，负责环境变量解析、SQLite 连接池初始化、数据库自动迁移执行、法律文档目录探测以及优雅退出 (SIGTERM)。
  - `internal/config/`：严格的环境变量白名单解析与配置项就绪度检查。
  - `internal/store/`：底层数据仓储层，管理用户账户、身份绑定、配对库、账单订阅与限流计数器。
  - `internal/api/`：HTTP 路由分发、RESTful 响应封包、Apple/GitHub OAuth 鉴权、APNs HTTP/2 推送代理以及短期 ES256 断言签发。
  - `migrations/`：纯 SQL 增量数据库迁移脚本。

### 5.2 本地运行、环境配置与集成测试

#### 1. 代码风格静态检查与单测套件
在提交服务端代码前，执行静态分析与单元测试：
```sh
cd Server/go
go vet ./...
go test -v ./...
```
测试用例全面涵盖真实 HTTP 路由调用与基于临时 SQLite 数据库的集成断言，不依赖外置 Docker 或外部数据库。

#### 2. 本地直接启动服务
在开发机本地启动调试实例，指定端口与临时数据库文件：
```sh
cd Server/go
PORT=18787 DATABASE_PATH=/tmp/account.db APPLE_BUNDLE_ID=dev.dsh.Whale go run ./cmd/accountservice
```
服务启动时会自动扫描并应用未执行的 SQL 迁移（通过 `schema_migrations` 表记录版本），同时调用 `ResolveLegalDir` 自动探测仓库下的法律条款文件 (`docs/legal/*.md`)。

### 5.3 生产环境部署标准 (systemd + nginx 反代)

在生产服务器（Debian / Ubuntu VPS）上，账号服务以 systemd 守护进程运行，并通过 Nginx 终结 TLS 证书反代接入。

#### 1. 静态二进制构建
确保构建出的可执行文件不含任何 CGO 符号依赖：
```sh
cd Server/go
CGO_ENABLED=0 go build -trimpath -o account-service ./cmd/accountservice
```
将生成的 `account-service` 部署至 `/opt/whale-go/account/account-service`。

#### 2. Systemd 单元配置 (/etc/systemd/system/whale-account.service)
```ini
[Unit]
Description=Whale Account & Push Service
After=network.target

[Service]
Type=simple
User=whale
Group=whale
WorkingDirectory=/opt/whale-go/account
EnvironmentFile=/etc/whale/account.env
ExecStart=/opt/whale-go/account/account-service
Restart=always
RestartSec=5s
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
```

#### 3. Nginx 代理配置示范
Nginx 负责公网 443 端口的 TLS 握手，并将流量反向代理到本地 18787 端口：
```nginx
server {
    listen 443 ssl http2;
    server_name account.chatwithai.icu;

    ssl_certificate /etc/letsencrypt/live/account.chatwithai.icu/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/account.chatwithai.icu/privkey.pem;

    client_max_body_size 1m;

    location / {
        proxy_pass http://127.0.0.1:18787;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

### 5.4 环境变量白名单与凭据安全约束

服务端配置均通过环境变量注入，生产环境中维护在 `/etc/whale/account.env`。**严禁将机密环境变量的值写入代码仓库、提交记录或公开文档中**。以下为关键环境变量清单及其缺省安全降级行为：

| 环境变量名称 | 作用与安全约束 | 缺省或未配置时的降级表现 |
|---|---|---|
| `PORT` | 服务监听的本地 TCP 端口（如 18787） | 缺省默认绑定系统指定端口 |
| `DATABASE_PATH` | SQLite 数据库文件的绝对存储路径 | 必填项，未配置则进程启动失败 |
| `APPLE_BUNDLE_ID` | 客户端主 App 的 Bundle Identifier | 校验 Apple 登录 token 的目标主体 |
| `ADMIN_TOKEN` | 管理台接口 (`/admin`) 的独立鉴权令牌 | 缺省时必须持有有效 Access 会话，否则访问 `/admin` 一律 403 |
| `CONTACT_EMAIL` | 法律条款页中的占位替换邮箱 | 缺省时页面原样显示占位符，`/healthz` 标记为未配置 |
| `APPSTORE_IAP_KEY_ID` | App Store Server API 的 Key ID (ES256) | 缺省时跳过 App Store 联机校验，`/v1/me` 返回已有本地状态 |
| `APPSTORE_ISSUER_ID` | App Store Server API 的 Issuer UUID | 配合 Key ID 签名请求，缺省同上 |
| `APPSTORE_PRIVATE_KEY`| App Store Server API 私钥明文内容 | 仅驻留内存，缺省同上 |
| `APNS_KEY_ID` | APNs 推送证书 Key ID | 推送必备凭据，缺任一项则 `/v1/push/relay` 返回 503 NOT_CONFIGURED |
| `APNS_TEAM_ID` | APNs Apple Developer Team ID | 同上 |
| `APNS_BUNDLE_ID` | APNs 推送目标 Bundle ID | 同上 |
| `APNS_PRIVATE_KEY_P8` | APNs 通信私钥 (.p8 文件内容) | 仅驻留内存，缺省同上 |
| `RELAY_TOKEN_SECRET` | 推送中继令牌的 HS256 对称签名密钥 | 缺省时所有推送端点直接回 503（无法签发也无法校验 relayToken） |
| `GITHUB_CLIENT_ID` | GitHub OAuth App 的 Client ID | 缺省时关闭 GitHub 登录，`/v1/auth/github` 返回 503 |
| `GITHUB_CLIENT_SECRET`| GitHub OAuth App 的 Client Secret | 配合 Client ID 使用，缺省同上 |
| `ACCOUNT_ASSERTION_KEY_JWK`| 签发跨系统断言的完整 ES256 私钥 JWK | 缺省时 `/v1/auth/assertion` 与 JWKS 接口返回 503，不影响主流程 |

---

## 6. 历史测量仪构建与测量协议

### 6.1 测量内核定位与数据面存活判据

根目录下的测量套件 (`Package.swift` / `TailscaleMeasure.xcodeproj`) 是针对 iOS 后台网络生命周期的专用探测工具。
- **核心目的**：回答在 iOS 锁屏或挂起切入后台约 30 秒后，tailnet 虚拟网卡接口上的 TCP 连接是否真实断开，以及从唤醒到完全恢复通信所需的时间。
- **判据标准**：严禁依据 Tailscale 控制面的 `Running` 状态进行主观推断，唯一可信判据为底层的真实 TCP dial 是否成功握手并收发字节。

### 6.2 macOS 链接冒烟工具构建与运行

在无需部署到手机的前提下，可通过本地 macOS 工具快速校验 Go 运行时符号与 Swift 胶水层的链接正确性：

```sh
xcrun swift build && "$(xcrun swift build --show-bin-path)/tailscale-link-smoke"
```

该命令先编译工程，随后执行二进制冒烟程序。如果输出中显示 Go 运行时成功初始化并打印了版本信息，即证明底层 C/Go 动态库与桥接头文件完全正常。

### 6.3 iOS 测量仪与人侧测量协议

iOS 真机测量包含网络环境配置与实体机前后台读秒操作，机器无法完全代劳。详细操作步骤与人侧验证规程已冻结在以下协议文档中：

- **权威实测协议**：参考 [docs/measurement-protocol.md](measurement-protocol.md)。
- **自动化测量流**：在真机连接并就绪后，可直接调用 `make measure-device`。该脚本会自动执行 Debug 编译、签名、安装、启动捕获控制台日志，并将解析后的最终数据写入 `docs/evidence/raw/` 目录下的测量卡片中。

---

## 7. 研发规范与工程质量门禁

### 7.1 Agent Notes 决策记录规范

本仓库在工程演进与架构调整上执行严格的决策记录制度，所有重大学术与工程决策必须具备明确的上下文与取舍推导：

1. **唯一记录目录**：`.agents/notes/` 是仓库内唯一的单次变更决策记录区。规则与格式见 [.agents/notes/README.md](../.agents/notes/README.md)。
2. **记录与文档边界**：
   - `docs/`：存放已固化的技术规格、冻结契约、系统架构与验收原始证据。
   - `.agents/notes/`：仅回答「为什么选此方案」以及「放弃了什么替代方案」，不重复抄录既有代码实现细节。
3. **文件路径规范**：
   所有记录必须符合 `{lifecycle}/{class}/yyyy-mm-dd-topic-title.md` 命名格式（其中 `lifecycle` 包含 `proposed`、`implemented`、`rejected`、`archived`；`class` 包含 `feature`、`bug-fix`、`simplification`、`architecture`、`process`、`testing`）。
4. **工作流纪律**：
   在动手修改非平凡逻辑前，先检索 `.agents/notes/` 中是否已有相关历史决策；改动完成后，必须在**同一个提交**中新增或更新对应的决策记录。

### 7.2 Git 提交守则与变更安全约束

为确保版本历史的清晰透明与团队协同安全，所有提交操作必须严格遵守以下准则：

- **改完即提交 (Commit upon change)**：每次完成特定功能、修复或文档补充后立即进行 Git 提交，确保原子性与可追溯性。
- **范围精细化**：通过显式路径（如 `git add docs/DEVELOPMENT.md`）暂存文件，严禁使用盲目的 `git add -A` 或 `git add .` 混入无意改动。
- **严禁破坏性 Git 指令**：未获明确授权前，绝对禁止执行 `git reset --hard`、`git clean`、`git checkout .` 等不可逆的代码抹除命令。
- **禁止表情符号**：Git Commit Message、代码注释、接口命名及文档正文中，严禁使用任何 emoji 表情符号。
- **推送权限分界**：本地 Commit 并不代表获得 Push 授权，未经允许不得向远程分支强行推送。

### 7.3 本地离线聚合门禁 (make check)

在完成代码或文档修改后，提交前的法定自检步骤为执行本地聚合门禁：

```sh
make check
```

`make check` 包含三项串行校验，全部在本地离线环境运行且不依赖任何物理设备：
1. **结构校验 (`make structure` / `scripts/check-structure.sh`)**：检查所有必需工程文件是否存在、Agent Notes 命名与标题格式是否符合规范、以及手写文档中的所有 Markdown 相对链接是否真实指向有效文件。
2. **协议单测 (`make test` / `RemoteKitTests`)**：运行 RemoteKit 的核心单测套件，验证 Protocol v1 帧编解码与状态机的正确性。
3. **排版对齐守卫 (`make alignment` / `scripts/check-alignment.sh`)**：检查 UI 代码中 `.firstTextBaseline` 行内的非文本图形是否正确挂载了 `dsOpticalMark`。

门禁退出码为 0 是变更合规的必要前提。
