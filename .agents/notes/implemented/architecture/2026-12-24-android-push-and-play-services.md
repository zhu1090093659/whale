# Agent Note: Android push and Play server contracts

Status: implemented

## Problem

既有推送只接受 APNs hex token，订阅只校验 App Store。Android 若复用这两个字段，只能得到不可投递的 FCM 登记或未经服务端确认的本地付费状态。

## Decision

追加 [协议 v1 §40](../../../../docs/protocol-v1.md) 的 `push.fcm.v1` 与可选 `platform`，Whale Server 按设备平台分流 APNs/FCM。Google Play 使用 subscriptionsv2 purchaseToken 校验和 Pub/Sub OIDC 通知，统一复用 subscriptions 到 entitlements 的权益链；契约见 [账号与订阅 §11](../../../../docs/account-and-subscription.md)。

## Alternatives considered

- **把 FCM token hex 化塞进旧字段：** 会改变 opaque token 语义，且旧宿主无法选择 Firebase 投递，否决。
- **客户端收到 Play 成功回调就授权益：** 无法防伪、恢复、撤销或跨设备同步，否决。
- **裸 Pub/Sub Webhook：** 知道 URL 即可改权益，必须 OIDC + audience + service account 验证并回读 Google 当前状态。

## Consequences

FCM、GitHub PKCE、Play 均通过 `go vet ./...`、`go test ./... -count=1` 与 `go test -race ./internal/api/ -count=1`。测试只使用本地 stub；真实 Firebase、Google Play、Apple 和外部 dsh-web 桥仍需部署与端到端验收。
