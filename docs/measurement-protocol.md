# 锁屏后 tailnet 数据面恢复 —— 人侧实测协议

目标：在真机上回答两个问题，15 分钟内做完。

- **Q1**：设备锁屏约 30 秒后回到前台，tailnet 连接是否真的死了？
- **Q2**：恢复可用需要多久？

**判据是真实 TCP dial 成功，不是控制面状态。** 控制面 `Running` 与数据面可用会脱钩（tailscale/tailscale#19504），所以 App 每轮同时记两个独立结果，`ctrl=` 那一栏永远不能当作"可用"。

本协议里标 **[人]** 的步骤只能由人做，机器无法代劳。

---

## 1. 前置条件（一次性，约 6 分钟）

### 1.1 Tailscale 账号与 tailnet  **[人]**

需要一个 Tailscale 账号和一个 tailnet。免费个人版足够。本机（Mac）目前**没有**安装 Tailscale，也**还没有任何 tailnet**，所以这一步从零开始。

### 1.2 Mac 加入同一 tailnet  **[人]**

1. 在 Mac 上安装 Tailscale：App Store 搜 «Tailscale»，或 <https://tailscale.com/download/mac>。
2. 用 1.1 的账号登录，菜单栏出现 Tailscale 图标且状态为 Connected。
3. 记下 Mac 的 tailnet IP：

```sh
# App Store 版的 CLI 不在 PATH 里，用全路径
TS=/Applications/Tailscale.app/Contents/MacOS/Tailscale
"$TS" ip -4          # 形如 100.x.y.z —— 这就是待会儿要填进 App 的 host
"$TS" status         # 确认 tailnet 里有这台 Mac
```

> 如果 `"$TS" status` 报 `Logged out`，先在菜单栏 App 里完成登录。

### 1.3 生成 auth key  **[人]**

管理后台 <https://login.tailscale.com/admin/settings/keys> → **Generate auth key…**

必须勾选：

| 选项 | 值 | 为什么 |
|---|---|---|
| Reusable | **勾** | 恢复阶梯的第 2、3 次尝试会换一个新身份重新认证，同一个 key 会被用第二次 |
| Pre-approved | **勾** | 否则每台新设备都要去后台手动批准，会卡死流程 |
| Ephemeral | 不勾 | 我们需要设备在 tailnet 里稳定存在便于观察 |
| Expiry | 默认即可（别选 1 小时以内） | 太短会在复测前失效 |

复制 `tskey-auth-…` 开头的字符串。它只显示一次。

**这个 key 是 bearer 凭据**：App 会把它存进 Data Protection Keychain（不是 UserDefaults，也不硬编码），并且日志里只记录 `authKey=stored(length=…)`，永不打印内容。

### 1.4 iPhone 准备  **[人]**

1. 用 USB 线连到 Mac，手机上点「信任此电脑」，输入锁屏密码。
2. 打开开发者模式：**设置 → 隐私与安全性 → 开发者模式 → 打开 → 重启**，重启后再确认一次。
3. 确认设备被 Xcode 看到：

```sh
xcrun devicectl list devices
# 期望看到 00008150-001C225C3EBB401C  iPhone 17 (iPhone18,3)
```

### 1.5 在 Mac 上起一个监听端  **[人]**

这是被 dial 的目标。它必须绑到 Tailscale 的地址上，App 才会真的穿过 tailnet。

```sh
python3 -m http.server 8080 --bind 0.0.0.0
# 另开一个终端自测：
curl -sS -o /dev/null -w '%{http_code}\n' "http://$("$TS" ip -4):8080/"
# 期望输出 200
```

保持这个终端开着。**端口 8080，host 是 `"$TS" ip -4` 的输出。**

---

## 2. 测量步骤（约 9 分钟）

### Step 1 — 装到真机  **[人，凭据]**

```sh
cd /Users/zcl/code/iphone_remote_use_dsh

# —— 首选：直接装"已预签名"的产物。本次已用你现有的通配 profile
#    （Team P7595YVTRB，ProvisionedDevices 含本机 iPhone UDID）构建好，
#    无需你自己填 Team ID，也无需 -allowProvisioningUpdates（没有创建任何新 profile）。
APP=build/DerivedDataSigned/Build/Products/Debug-iphoneos/TailscaleMeasure.app
xcrun devicectl list devices     # 期望看到 00008150-001C225C3EBB401C 不再 unavailable
xcrun devicectl device install app --device 00008150-001C225C3EBB401C "$APP"
xcrun devicectl device process launch --console \
  --device 00008150-001C225C3EBB401C dev.dsh.TailscaleMeasure

# —— 回退：仅在换机或上述 profile 失效时才自己签。
#    注意 -allowProvisioningUpdates 会在你的开发者账号里创建/更新 profile，属对外副作用。
xcodebuild -project TailscaleMeasure.xcodeproj -scheme TailscaleMeasure \
  -sdk iphoneos -destination 'id=00008150-001C225C3EBB401C' \
  -configuration Debug -derivedDataPath build/DerivedData \
  DEVELOPMENT_TEAM="<你的 Team ID>" CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates build

xcrun devicectl device install app --device 00008150-001C225C3EBB401C \
  build/DerivedData/Build/Products/Debug-iphoneos/TailscaleMeasure.app
```

也可以直接开 Xcode 按 ▶。也可以用 `scripts/install-on-device.sh`（同样的命令，参数化）。

### Step 2 — 填三个框  **[人]**

打开 App «TS Measure»：

- **目标**：`100.x.y.z`（1.2 得到的 Mac tailnet IP），端口 `8080`（1.5 的端口）
- **auth key**：粘贴 `tskey-auth-…`

底部会显示 `Keychain: not set`；粘贴后按开始会自动写入，并变成 `Keychain: stored(length=…)`。

### Step 3 — 开始探测，确认 dial 成功（**门禁**）  **[人]**

点「开始探测」。**必须等到日志里出现 `dial=OK(…)` 才继续。**

```
[2026-…T…Z] t=+3.1s gen=1 ctrl=Running dial=OK(142ms)  (ctrl done@+3.28s dial done@+3.29s)
```

- 30 秒内没有 `dial=OK` → **停下**，按这个顺序查：Mac 的 listener 还在跑吗；端口对不对；auth key 是否 Reusable + Pre-approved；管理后台里是否出现了一台叫 `dsh-ios-measure` 的设备。
- 这一栏同时能看到 `ctrl=`：**只要 `dial` 不 OK，`ctrl=Running` 不算数。**

### Step 4 — 锁屏 2 分钟  **[人]**

**保持 App 在前台**，然后按侧边按钮锁屏。等满 **2 分钟**。

- 不要切到别的 App 再锁屏——那是"后台"而不是"锁屏"，是被测场景之外的另一件事。
- 不要拔线、不要动手机。锁屏后 iOS 会在约 30 秒内挂起进程并回收 socket。
- 日志文件在文档目录里持续落盘，所以即使进程被回收，记录也在。

### Step 5 — 解锁，然后别动  **[人]**

解锁屏幕，**立刻让测量 App 回到前台**（不解锁就回到前台是不可能的，解锁动作本身就是信号）。回到前台后 App 会立刻打一轮探测，不等那 3 秒的间隔。

### Step 6 — 看「关键时间戳」面板（约 2 分钟后读数）  **[人]**

不用翻日志，界面上直接有五行。全部读出来后对照第 4 节的判读表。

### Step 7 — 导出日志  **[人]**

点右上角「导出日志」→ share sheet → 存到 Files，或 AirDrop 到 Mac。

导出的就是那份日志文件本身（Documents 里的 `measure-YYYYMMDD-HHmmss.txt`），内容与屏幕一致，包含：

- 会话头（设备型号、iOS 版本、`linkedTailscale=v1.104.1`、目标、hostname、controlURL、各超时、恢复策略）
- 每个 `MILESTONE` 行（关键时间戳就在这里）
- 每轮一行的 `ctrl=` / `dial=` 记录

**不想用 share sheet 的话（备用路径）** 也可以在 Mac 上采标准输出，日志同样镜像到 stdout：

```sh
xcrun devicectl device process launch --console --device 00008150-001C225C3EBB401C dev.dsh.TailscaleMeasure
```

> 这条路径在 iOS 27 上**未经我验证**（我手上没有可用设备）。所以主路径是 Documents + share sheet，stdout 采集是备选。

---

## 3. 对照组：官方 Tailscale App  **[全部由人完成]**

目的是拿到 baseline：**同一台 iPhone、同一个 tailnet、同样锁屏 2 分钟，官方实现需要多久恢复可用？** 没有这个数，单独看测量 App 的数字无法判断"这是 iOS 的网络策略"还是"这是用户态 netstack 的缺陷"。

1. iPhone 上从 App Store 安装官方 Tailscale，用同一账号登录，开启连接。
2. 在 Mac 上查 iPhone 的 tailnet IP（管理后台 Machines 页面，或 `"$TS" status`）。
3. 在 Mac 上开着这个循环：

```sh
TS=/Applications/Tailscale.app/Contents/MacOS/Tailscale
IPHONE=<iphone-tailnet-ip>
while true; do
  printf '%s ' "$(date +%H:%M:%S)"
  "$TS" ping --c 1 --timeout 3s "$IPHONE" 2>&1 | tail -1
  sleep 1
done
```

4. 确认循环在**锁屏之前**就是成功的（`pong`）。记下墙上时间。
5. iPhone 上保持 Tailscale 连接 + 保持 App 在前台，锁屏 2 分钟，解锁。
6. 在循环输出里找**解锁那一刻之后第一次成功**的时间，差值就是对照组秒数。

**预期与注意**：官方 App 是 Network Extension（packet tunnel provider），tunnel 由系统保持，很可能**根本不断**。那就记「未断开」——这是有效且重要的结果，不是测量失败。对照组的价值在于把差异归因到 NE/真 utun 与用户态 netstack 的区别上。

---

## 4. 判读表

四个时间戳都是在**解锁回到前台**之后读的；`t=` 是相对本次会话开始（按「开始探测」那一刻）。

| 时间戳（界面标签） | 日志 kind | 它到底在说什么 | 好的数值 | 坏的数值 | 结论倾向 |
|---|---|---|---|---|---|
| **检测到失效** | `failureDetected` | 连续 3 轮 dial 失败后，我们宣布数据面死了 | 解锁后 **≤ 15 s** 出现 | **从未出现** | 从未出现 = 锁屏没有杀死数据面（或 App 没在跑）。那 Q1 的结论是"没死"，要回去核对 #21353 的复现条件 |
| **恢复开始** | `recoveryStarted` | 开始按阶梯重建 node | 与上一行间隔 < 1 s | 与上一行间隔很大 | 只是我们的反应延迟，不是被测系统的性质 |
| **旧 close 返回** | `oldNodeCloseReturned` | 被丢弃的旧 `tsnet.Server` 的 `Close()` **到底什么时候才返回** | **< 5 s** | **数分钟**，或整个会话结束都没出现 | 数分钟 = 坐实了"close 卡在 darwin 路由监控"的观察，本设计"永不 await close"是必要的而非过度防御。它发生在新节点已经在跑之后，所以**不拖慢恢复** |
| **新节点 Running** | `newNodeRunning` | 新 Server 的控制面到了 Running | **1–10 s** | 45 s 预算内**从未出现** | 从未出现 = 新 Server 连控制面都上不去，先查 auth key / 网络，**别急着下"重建也没用"的结论** |
| **首次 dial 成功** | `recoveryDialRecovered` | 新 Server 上第一次真实 TCP dial 成功 | **< 30 s** | **> 90 s**，或出现 `recoveryExhausted` | **这就是 Q2 的答案。** < 30 s → "重建 node"这条架构路线可行 |

### 组合判读（比单个数更重要）

| 观察到的组合 | 结论 |
|---|---|
| `newNodeRunning` 出现，但 `recoveryDialRecovered` 一直不出现 | **控制面 up、数据面仍死** —— #19504 在"全新 Server"下依然复现。重建 node 不足以救回来，需要考虑进程级重启或换 NE 路线 |
| 用满 3 次尝试都没恢复（`recoveryExhausted`） | tsnet 在 iOS 上**进程内不可恢复**。架构决策必须改（进程重启 / NE / 不做锁屏后存活） |
| attempt=1（保留身份）失败，attempt=2（新身份，policy=fresh）才成功 | 保留身份的轮换不够；恢复代价里要算上重新认证的时间，且 auth key 必须 Reusable |
| attempt=1 就成功，且 `首次 dial 成功` < 30 s | 最好情况：**锁屏会杀死数据面，但"新建一个 tsnet.Server"能救回来，代价几十秒**。产品上可以接受（在回到前台时静默重建），但要接受这几十秒的不可用窗口 |
| 对照组从未断开 + 测量 App 必断 | 差异来自 **NE/真 utun vs 用户态 netstack**，而不是"iOS 的锁屏网络策略本身"。这直接支持"要么用 NE，要么接受重建" |
| 对照组也断了几十秒 | 那这是 iOS 层面的普遍行为，用户态 netstack 只是其中一种受害方式，结论会温和得多 |

### 怎么判断"这次测量是可信的"

- 会话头里 `linkedTailscale=v1.104.1`（不是 `unknown`）→ 真库被链进去了。
- Step 3 出现过 `dial=OK` → 目标真的可达，后面的 FAIL 不是配置错误。
- `dial=FAIL(timeout)` 是 `context deadline exceeded` 的归类 → 意味着 netstack 接受了 connect 但握手没完成（这是"数据面死了"的样子）；如果 reason 是别的字符串，去看日志里的原文。

---

## 5. 只能由人完成的步骤（清单）

机器（我）做不到、也不需要做到的：

1. **创建 Tailscale 账号与 tailnet**，以及在管理后台生成 auth key（1.1 / 1.3）。网页控制台，需要人登录。
2. **在 Mac 上安装并登录官方 Tailscale**，确认两台设备在同一 tailnet（1.2）。
3. **iPhone 的 USB 信任**：插线后点「信任此电脑」并输入锁屏密码（1.4）。
4. **打开开发者模式**并重启：设置 → 隐私与安全性 → 开发者模式（1.4）。
5. **填入你自己的 Team ID / 签名凭据**（Step 1）。签名密钥只在你的机器上，且这一步会触碰 Xcode 账号状态——本任务明确不动它。
6. **物理锁屏与解锁动作**（Step 4 / Step 5）。这正是被测事件本身，无法脚本化。
7. **在 iOS 上点 share sheet 导出日志**（Step 7），或授权 Mac 用 `devicectl --console` 采集。
8. **对照组的全部操作**：装官方 App、登录、连接、在 Mac 上盯 ping 循环并记时（第 3 节）。

---

## 6. 注意事项与已知的坑

- **不要给 App 加 `UIBackgroundModes`。** `App/Info.plist` 里刻意没有它。加了会改变被测行为（进程不再被正常挂起），整个测量就废了。
- **每轮 3 秒是间隔不是周期。** 一轮里两个子探测并发跑，dial 超时 3 s、ctrl 超时 5 s，所以极端情况下两轮之间可能到 8 s。日志里的 `t=` 是权威时间，别用轮次数去算秒数。
- **Keychain 身份会在删 App 之后残留。** iOS 不保证删 App 时清理 Keychain，所以重装不一定会得到全新身份。要硬重置，改 `Sources/MeasureKit/ProbeEngine.swift` 里的 `primaryNamespace` 常量值后重新构建（一行改动）。封装另外提供了 `Node.eraseState(directory:stateNamespace:)`，需要在 UI 上挂一个重置按钮时可以用，但本任务明确要求界面只保留指定控件，所以没有挂。
- **恢复阶梯的身份策略是写死的**：第 1 次 `policy=preserve`（复用 Keychain namespace，同身份，不需要重新认证），第 2、3 次 `policy=fresh`（新 namespace，新机器密钥，需要 auth key）。日志里每次都会打 `policy=`，别猜。
- **每个新代用一个独立 state 目录**（`tsnet-state/gen-000N`），因为旧节点可能还占着上一个目录。
- **不单例化 node、不持久化 loopback 地址。** 封装根本没有暴露 `tailscale_loopback`；控制面读取走 `LocalClient` 的进程内 LocalAPI，dial 走 `tsnet.Dial`。所以"loopback 地址永久 stale"这个已知问题在**控制面读取路径上不适用**——但它是否在别的路径上仍然咬人，需要真机确认。
- **测量期间别让 Mac 睡眠。** Mac 睡着了 listener 也没了，会污染结果。`caffeinate -i python3 -m http.server 8080` 更稳。
- **一次会话只测一个变量。** 想测"后台"就切 App，想测"锁屏"就按侧边按钮，别混。
