# Agent Note: TestFlight 上传与 ASC API 的八个坑

Status: implemented

## Problem

把 1.0.1（build 3）发上 TestFlight 并分发到内外两组，这件事本身只有五步：升版本号、归档、
导出上传、挂组、提审。但每一步都有一处「构建绿、命令 exit 0、结果却是错的或不生效」的地方，
而它们都不会在失败信息里说出来。记下来是因为下一次发版会一模一样地再踩一遍。
（2026-11-08 发 1.0.2 又踩出第八条：Xcode 的 Apple 账户掉了。）

## Decision

按「先证后做」的顺序固化下面七条，不靠记忆：

1. **ASC API 的 JWT 必须用 IEEE-P1363（raw R||S，64 字节）签名。** Node 的
   `crypto.createSign('SHA256').update(input).sign({ key, dsaEncoding: 'ieee-p1363' })`。
   用默认的 `der`（71 字节）时 Apple 一律回 **401 NOT_AUTHORIZED**，报错文案只说
   「credentials are missing or invalid」——这条错误会把人引向「换 key / 换 issuer」，
   而这轮就是那样白烧了两轮。凭据本身没问题。
2. **`SubscriptionKey_*.p8` 不是 ASC API key。** 它签的是 App Store Server API / IAP，
   拿来签 Connect API 同样 401。`~/.config/dsh/asc/` 里可用的是 `AuthKey_<KID>.p8`，
   kid 就是文件名里那 10 位。issuer 在同目录的 `issuer-id`。
3. **内部 beta 组不允许显式挂构建。** `GET /v1/betaGroups` 里若某组
   `isInternalGroup=true` 且 `hasAccessToAllBuilds=true`，它自动覆盖全部构建；
   `POST /v1/betaGroups/{id}/relationships/builds` 会回 **422**
   「Builds cannot be assigned to this internal group.」——那不是权限也不是缺字段，
   是设计。**内部测试员不需要「挂构建关系」这一步；但出口合规未答时内部测试同样装不上（见第 4 条补充）。**
4. **外部组 422「Build is not in an externally assignable state」的真因是出口合规没答（内部组同样受此限制）。**
   `GET /v1/builds?fields[builds]=usesNonExemptEncryption` 为 `null` 就是没答；
   答过之后变 `false`。这一步**在 API 上写不了**（见第 5 条），只能在网页
   TestFlight → 构建 → 「缺少合规信息」里点。
   **2026-12-26（build 6）补充：** 工程不写 `ITSAppUsesNonExemptEncryption` 时，新上传构建
   `usesNonExemptEncryption` 必为 `null`，此时 `buildBetaDetail` 的 `internalBuildState` 与
   `externalBuildState` 都是 `MISSING_EXPORT_COMPLIANCE`——内部组一样卡在不可安装。账号持有人
   网页答完保存后，实测约 45 秒内 `internalBuildState` 变为 `IN_BETA_TESTING`（内部可装）。
5. **这把 ASC key 对写接口是只读的，换角色也不变。** 同一把 key 读全部 200、写全部 403
   「This request is forbidden for security reasons / The API key in use does not allow this
   request」，实测踩到三处：`PATCH /v1/builds/{id}`（补合规）、
   `PATCH /v1/betaAppLocalizations/{id}`（写隐私政策 URL）、
   `POST /v1/betaAppReviewSubmissions`（提 beta 审核）。把 key 角色改成 App Manager 之后
   重测仍是 403。结论：**这三件事只能网页做，或换一把真正有写权限的 key**，不要在这上面
   反复重试（每次重试都是同一条 403）。
6. **`xcodebuild -exportArchive` 带 `destination=upload` 时，导出目录会被回收。**
   命令结束后 `build/upload-1.0.1/` **不存在**是正常现象，不是失败。
   判断成功只看日志那三行：`Uploading … is complete` / `Uploaded package is processing` /
   `Upload succeeded`。
7. **构建上传后不会立刻出现在 ASC。** 要轮询 `GET /v1/builds?filter[app]=…&sort=-uploadedDate`
   直到出现对应 `version`，并读 `processingState`（`PROCESSING` → `VALID`）。
   这一轮 build 3 的 `uploadedDate` 是 06:02:29 UTC，第一次成功读到（06:09:38 UTC）时已是
   `VALID`，全程没观察到 `PROCESSING` —— 所以**「没观测到处理中」不等于「上传即完成」**，
   只能说明轮询粒度粗。

8. **`-exportArchive` 用的是 Xcode 里登录的 Apple 账户，账号一掉两条路同时断。** 2026-11-08 发
   1.0.2（build 4）时 `defaults read com.apple.dt.Xcode DVTDeveloperAccountManagerAppleIDLists`
   已是空的 `IDE.Identifiers.Prod = ( )`，钥匙串里也没有 `idmsa.apple.com` 登录项，于是
   `destination=upload` 报 `error: exportArchive Failed to Use Accounts` 加
   「App Store Connect access for … is required」；退一步只导 IPA 是
   `error: exportArchive No signing certificate "iOS Distribution" found`（本机四张签名身份全是
   Apple Development，没有分发证书）；补上 `-authenticationKeyPath / -authenticationKeyID /
   -authenticationKeyIssuerID` 再跑，报的是 `Cloud signing permission error` ——
   **分发证书是云托管的，那把 ASC API Key 顶不了账号会话**。恢复只有一条路：账号持有人在
   Xcode → Settings → Accounts 重新登录（含双重认证）；登录后同一条命令加
   `-allowProvisioningUpdates` 一次过，**归档不用重建**。
9. **「`VALID`」不等于「内部可装」；上传进程不能被短超时外层脚本连带杀掉（2026-12-26 build 6 实测）。**
   - 内部可装的权威判据是 `GET /v1/builds/{id}/buildBetaDetail` 的 `internalBuildState`（`IN_BETA_TESTING`），
     不是 `processingState=VALID`。marketing 版本用 `/v1/builds/{id}/preReleaseVersion` 单独读：
     `include=preReleaseVersion` 的 `included` 实测没返回条目，`filter[version]` 在收录延迟期也查不到，
     用 `filter[app]` + `sort=-uploadedDate&limit=50` 拉回列表客户端过滤最稳。
   - 本次 12:57:43 UTC 日志已报 `Upload succeeded`，直到约 9.5 分钟后（13:07 UTC）才在 `/v1/builds` 列表出现且已是 `VALID`；
     前几分钟查不到属正常收录延迟，轮询等待即可，别因此重传。
   - 首次上传包在外层 120 秒默认超时的前台程序里，`run_code` 超时把 `xcodebuild -exportArchive` 连带终止
     （只留下 2 行初始化日志、ASC 未收到包）；放到独立后台任务里运行才一次传成。中断后重传前先查
     `ps` 与 ASC 最新构建确认上次没传成。
   - 当天经用户当次明确授权又试了一次 `PATCH /v1/builds/{id}`（`usesNonExemptEncryption=false`），仍原样 403
     `FORBIDDEN_ERROR`，第 5 条结论未变；随后由账号持有人在网页作答完成。
   - 统一的迭代发版顺序与完成判据已收进 [release-process.md](../../../../docs/release-process.md) 与
     [统一发版流程记录](2026-12-26-unified-release-process.md)，由 `make release-*` 执行。

另有两条与真机取证有关、这一轮也踩到的：

- `xcrun devicectl device process launch` 给 App 的参数必须用 `--` 分隔，否则 devicectl 把
  `-WhaleOrigin`/`-AppleLanguages` 当成自己的选项，报 `Missing value for '-t <seconds>'`，exit 64。
- 设备 `Device State: unavailable` 与 `CoreDeviceError 4016`（`CurrentlyAssertableStates` 为空）
  是「手机没在局域网上广告自己」——锁屏休眠或离网。此时 `dns-sd` 解析 `.local` 会拿到
  Clash TUN 的 fake-IP（198.18.x.x），那不是 DNS 故障。点亮解锁即恢复，不必改网络配置。

## Alternatives considered

- **用 `altool` 代替 `xcodebuild -exportArchive`**：`altool` 需要 Apple ID + app-specific
  password 或 ASC 凭据；而 `-exportArchive + ExportOptions-upload.plist` 用 Xcode 里已登录的
  团队账号即可，这轮就是这么跑通的（`Remote/build/ExportOptions-upload.plist` 是既有产物）。
- **给 key 提权后硬重试写接口**：试过了，仍 403。继续重试只是把同一条错误再读一遍，
  所以改成「网页做或换 key」，并把这条写进记录而不是留在记忆里。
- **自己编合规声明与隐私政策 URL**：不允许。合规声明是法律事实，必须由账号持有人确认
  （这轮是用户自己在网页点的）；隐私政策 URL 取自仓库已有的权威地址
  `https://account.chatwithai.icu/legal/privacy`（`docs/legal/README.md` 指的就是它，实测 200）。

## Consequences

- 发版顺序按 [release-process.md](../../../../docs/release-process.md) 统一执行：确认 Xcode 还登录着（第 8 条）→ 升版本号（三个 target 一起，`project.yml` + `xcodegen`）→ 归档 → 后台任务跑 `-exportArchive` 上传 →
  看日志三行判定成功 → 只读轮询到 `VALID` 并查 `buildBetaDetail.internalBuildState`；遇 `MISSING_EXPORT_COMPLIANCE`（或隐私政策 URL 缺失）由账号持有人网页作答 → 内部组到 `IN_BETA_TESTING` 才算内部可装；外部组挂载与提审只在当次明确要求时网页做。想跳过「网页」写权限边界都会撞上第 4、5 条。
- 外部测试的另外两项前置条件这轮也查清了：`betaAppLocalizations` 只有 `en-US`
  （描述是 `demo test,please feadback bug info`），`betaLicenseAgreement.agreementText` 为
  `null`。它们这轮没阻塞提审，但值得在下次对外前补齐。
- App 本体当时是 `WAITING_FOR_REVIEW`（1.0 那条 App Store 版本），与 beta 审核各走一条线，
  不要把它当成提审失败。
