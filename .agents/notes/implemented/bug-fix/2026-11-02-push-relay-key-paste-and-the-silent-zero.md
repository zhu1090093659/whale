# Agent Note: APNs 私钥的粘贴形态，与「已接受、投递 0」的静默

Status: implemented

## Problem

真机现象：手机连了两台宿主，只有 `Mac` 会在通知中心响，另一台（local1）从来没推过。链路逐层查下来是两处缺陷叠在一起，本条记录账号服务这一处，宿主那一处（桥的缺省中继地址指向已退役的 `account.dsh-market.com`）归 dsh-web 仓库自己的记录。

账号服务把 `APNS_PRIVATE_KEY_P8` 当 base64 读（`importP8PrivateKey`：先 `pem.Decode`，认不出就剥掉 PEM 标记再 base64 解码）。线上 `/opt/whale-go/account/account.env` 里那份值是**原始 PEM、换行被写成字面的反斜杠 n**，且少一个换行，于是 `pem.Decode` 认不出，正文连同标记被当成整段 base64 去解码：

```
{"level":"warn","message":"push relay delivery failed","detail":"decode p8: illegal base64 data at input byte 204","pushType":"alert"}
```

失败点不在投递，而在铸 provider token，所以每一次投递都停在这里；而契约规定 `/v1/push/relay` 对任何结局都答 200，于是桥看到的只有 `{ok:true,delivered:0,dead:0}` —— 与「去重跳过」逐字相同。72 小时日志里 37 次 401（宿主地址那一处缺陷）加 3 次 `decode p8`，一条都没投出。

## Decision

两件事，一件是部署，一件是代码。

1. **部署**：dj 上 `/opt/whale-go/account/account.env` 的 `APNS_PRIVATE_KEY_P8` 改写为**同一把私钥的 PKCS#8 DER 的 base64**（200 字符，首个字节 `0x30`）。改前备份 `account.env.bak-p8-*`、`account.env.bak-p8b-*`；改后 `systemctl restart whale-account-go`，`/healthz` 200，用一枚有效 relayToken 与全新 sessionId 实投一条，返回 `{ok:true,delivered:1,"dead":0}`。密钥本体逐字未变（同一份 `AuthKey_*.p8`，sha256 前 16 位一致），改的只是编码形态。
2. **代码**（`Server/go`）：`importP8PrivateKey` 在 `pem.Decode` 之外增加 `pemBody` 一条路 —— 认两条 PEM 标记之间的正文，与标记各占几行、有没有紧跟换行无关；`cmd/accountservice` 的启动检查 `warnings()` 增加一条：`APNS_PRIVATE_KEY_P8` 解析不了就在启动时说出来（`CheckPrivateKeyP8`），不再只靠投递路径上每条事件一行 warn。用例 `internal/api/apns_key_test.go` 覆盖五种粘贴形态与一份不含密钥的文本。

## Alternatives considered

- **只改部署，不动解析**：落选。这正是这类故障的形状 —— 一份手写的密钥在部署当时看起来「配好了」（`apns: configured` 只说明环境变量在，不说明它能签名），而错误只在投递时出现、且被 200 掩盖。
- **部署侧统一用 PEM 原文，把服务端改成读 PEM**：落选。systemd 的 `EnvironmentFile` 里没有多行值，PEM 原文必然要经过某种转义；接受转义后的形态比要求部署方记住一种转义规则可靠。
- **让 `/v1/push/relay` 把「铸不出 token」答成非 200**：落选。该契约是冻结的（投递面任何结局都是 200，桥按 `delivered`/`dead` 读结果），为一个可自愈的配置错误改协议，会把所有既有桥都放到契约的两侧。
- **在服务端缓存「已失败」状态并跳过后续投递**：落选。修好密钥之后第一次投递就会被自己的缓存挡住，等于让一次配置错误变成一次重启事故。

## Consequences

- 线上：relay 路的投递现在真的到达 APNs（`delivered:1` 实测），local1 那台宿主的通知因此有了通路。
- 加固已部署到 dj：`GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -trimpath` 交叉编译、`install` 到线上单元 `ExecStart` 指的 `/opt/whale-go/account/account-go`（README 资源表原先写成 `account-service`，已同步改正），`/opt/whale-go/account/account-go.bak-20261102122428` 是回滚点；重启后 `sha256` 前 16 位与本地构建一致（`e0eb172ae54794cd`）。
- 部署侧两份 `account.env.bak-p8-*`（旧形态的值，含同一批密钥）在验证通过后已删除；`account-go.bak-*` 保留作回滚点。
- 「已接受、投递 0」这个返回形状本身没有变：它是契约的一部分，本次只把它的**原因**从一条藏在投递日志里的 warn 提到启动时的一行。

### 证据

- `cd Server/go && go build ./... && go test ./...` → `ok dsh/accountservice/internal/api 6.547s`（全套通过）。
- dj：`systemctl is-active whale-account-go` → `active`；`curl https://account.chatwithai.icu/healthz` → `200`。
- 实投：`POST /v1/push/relay`（有效票据 + 全新 sessionId）→ `{"ok":true,"delivered":1,"dead":0}`。
- 部署后：`systemctl is-active whale-account-go` → `active`，`/healthz` → `{"ok":true,...}`，启动日志有 `capabilities`、`APNS_PRIVATE_KEY_P8` 警告 0 条，再投一条仍 `delivered:1`。
