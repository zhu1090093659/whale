# Agent Note: Android 应用内自动更新与跨版本更新说明

Status: implemented

## Problem

Android 端此前只能从 GitHub Releases 手动下载 APK，应用内没有自动检查、没有更新提示、也没有更新说明。仓库的官方 Android 发布包全部标为 GitHub pre-release，且旧流水线 `versionName` 恒为 `0.1.0`、只有 tag 后缀的构建号在变——直接读 `/releases/latest` 或只比 `versionName` 都会漏掉新版本。用户跨几个版本升级时，只看最新一版的说明会漏掉中间版本的变更。

## Decision

- 在 `android/app/src/main/java/dev/dsh/whale/update/` 新增独立于会话 WebSocket 的更新域：GitHub `/repos/zhu1090093659/whale/releases?per_page=100` 列表检查、版本比较、APK 下载校验与安装器桥接，以及应用级 `UpdateController` 状态机。
- **包含预发布并逐版本聚合**：只认非草稿、`android-v` 前缀且带 APK 资产的 release；版本比较先比 SemVer 数字段与预发布段，再比 tag 中 `-build.N`（即 `versionCode`）。`UpdateOffer` 保存全部高于已装版本的 release，弹层按由新到旧逐版本卡片渲染 Markdown 说明（最多展开 20 个版本卡片，更多给 GitHub 链接），并剥掉 CI 页脚里的校验哈希与证书行。
- **自动检查克制、手动检查明确**：`WhaleApplication` 在前台启动（`startedActivities` 变 1）时触发自动检查；默认开启，设置页「关于 → 自动检查更新」可关。成功后 24 小时节流，失败后 1 小时重试节流；自动检查失败完全静默、不弹错误也不把设置页标红。发现新版本时每个进程对同一 tag 最多自动弹一次；节流期内重开 App 不重复弹窗，但设置页版本行常驻「发现新版本」提示。手动点版本行立即打开弹层（无缓存 offer 时立即检查），手动检查反馈「已是最新 / 暂时无法检查」并附浏览器 Releases 兜底。
- **可离线下发的缓存但不陈旧**：最近一次可用 `UpdateOffer` 持久化在 `whale.updates.v1` SharedPreferences；恢复时按当前已装版本重新过滤，已升级到该版本后旧缓存自动失效。
- **下载与安装安全边界**：下载在控制器 `scope` 中运行，关闭弹层不中断，支持取消并清理 `.part` 文件。安装前必须拿到期望 SHA-256（GitHub asset `digest`、正文校验行、或 `.sha256` 资产，缺摘要直接拒绝并建议浏览器下载），流式下载时同步算哈希；随后用 `PackageManager` 核对包名、`longVersionCode` 不降级、APK 签名证书摘要与已装应用证书（含轮换历史）有交集，任一不符删除安装包。通过后才用 `FileProvider` `content://` 拉起系统安装器。缺「安装未知应用」权限时保留 `Ready` 状态与引导横幅，用户从系统授权页返回（`onActivityResumed`）自动继续安装。安装包缓存只保留当前要装的 APK。
- **调试包明确提示**：`debug` 构建签名与 CI 正式密钥不同，弹层顶部显示警告并提供浏览器打开链接；系统安装器拒绝跨签名覆盖时不伪造「已安装」状态。

## Alternatives considered

- **读 `/releases/latest`：** GitHub 该端点忽略 `prerelease=true`，而本仓 Android 发布全部是 pre-release，会永远查不到官方包，故否决。
- **只比最新一版的更新说明：** 跨多个版本升级的用户看不到中间版本的修复与新功能；用户明确要求多版本聚合说明，故改为聚合区间内全部 release。
- **引入第三方 jsDelivr / 镜像 CDN 下载 APK：** 参考项目为应对国内 GitHub 不可达做了多镜像，但镜像分支缓存滞后与域名信任是额外风险；本仓发布物有 GitHub SHA-256 摘要可核，首版坚持官方源并保留浏览器手动兜底，不引入额外镜像基础设施。
- **追求「零点击静默安装」或 Root/Shizuku 特权安装：** 普通侧载应用受 Android 系统限制无法跳过用户确认；引入特权框架超出客户端边界且违背最小权限原则。目标定为「应用内下载校验后只剩系统那一次确认」。
- **把更新检查放进协议 WebSocket 或桌面桥接：** 宿主桥只负责会话与看板协议，更新是手机到 GitHub Releases 的事，混进桥协议会把离线状态与宿主在线状态耦合在一起。

## Consequences

- 用户在中国大陆等 GitHub 直连不稳的网络下，自动检查失败不会打扰使用；手动检查给出明确原因与浏览器链接。
- Android 系统仍会弹安装确认，首次还需用户在系统页允许「安装未知应用」，这是平台硬边界而非缺陷。
- 调试签名的本地构建无法被正式包覆盖安装，弹层与设置说明都写明必须先卸载（清除配对）。
- **未证明：** 本机没有连接 Android 真机或模拟器（`adb devices` 为空），更新链路已通过纯 JVM 单测（MockWebServer 接口测试、控制器状态机测试）与 Robolectric 渲染测试，但尚未在物理手机上跑通「旧正式包下载新正式包并覆盖安装」。按仓库规则不能宣称真机已验收。
