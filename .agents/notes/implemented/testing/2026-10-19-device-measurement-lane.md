# Agent Note: 真机链路测量通道

Status: implemented

## Problem

已有的性能通道 [四条用户路径的无头性能基准](2026-10-17-performance-benchmark-lane.md) 是**本地 CPU lane**：跑 release 产物、四条路径全部在进程内、不碰 socket。它对「网络传输时延」与「网络稳定性」一个数都给不出。

真机链路的数字此前只能手工拿：[M2 实测](../../../../docs/ios-m2-evidence.md) 的「升级 2.68 s、往返 0.5–0.9 s、watchdog 83.2 s 才发现断线」是事后把两行时间戳做差读出来的。这种做法既不可复跑，也没有人能证明下一次读数还是同一个口径。

## Decision

新增 `make measure-device`（`scripts/measure-device.sh`）：构建 Debug 真机包 → 安装 → 可选地取一次性配对令牌 → 以 `devicectl --console` 抓原文 → 由 `scripts/measure-card.py` 解析成测量卡。原始日志、卡片、构建日志三者都落 `docs/evidence/raw/<时间戳>-measure-device.*`。

三条实现事实值得记住：

- **App 参数必须放在 `--` 之后**。`devicectl device process launch` 会把 `-WhaleBootstrapToken` 拆成短选项簇并撞上它自己的 `-t <seconds>`，报 `Missing value for -t`，App 根本不启动。手工敲命令的人一定会踩。
- **解析契约可离线验**。`scripts/fixtures/measure-device-fixture.log` 是手写的六族令牌样本，`measure-card.py --self-check` 逐项比对期望值，并含一条负向断言（抽掉 watchdog 行必须非零退出）。缺任何一族令牌，卡片不生成、进程非零退出——不会打出一张全零的假卡。
- **卡片不回显敏感内容**。只挑令牌名对应的数字，令牌本身、会话标题、提示词、帧体都不进卡片。

## Alternatives considered

- **扩展 `make bench` 而不是新开 lane**：落选。bench 的口径是 release 产物 + 零网络依赖，塞进真机与隧道会破坏它「离线可跑」的前提，也会让两条口径混在一个出口里。
- **Release 真机包 + XCUITest 点按驱动**：落选。DEBUG 驱动参数只在 Debug 生效，Release 下只能靠点按；而本轮的判定量是链路时延与字节，同配置前后对比即可，把周期换成 UI 自动化不划算。代价是判定数字来自 Debug 构建，标注在卡片与报告里。
- **继续人工读日志**：落选。M2 已经证明手工差分会算错口径，而且不可复跑。

## Consequences

- 真机测量要求设备解锁并信任本机；锁屏时 `devicectl` 直接 `RequestDenied`，lane 会给出中文原因而不是让解析器报「六族全缺」。
- 判定数字来自 Debug 构建：比值与字节数有意义，绝对耗时只在这一个配置内可比。
- `docs/evidence/raw/` 只收原始抓取；提交前跑一次 `make check` 确认结构门禁仍然通过。
