# docs/legal — 法律文案的正文源

Status: 生效。这里的两份文件是 Worker 直出页面的正文源，不是给人读的离线副本：

| 文件 | 线上地址 |
|---|---|
| [privacy-policy.md](privacy-policy.md) | <https://account.chatwithai.icu/legal/privacy> |
| [terms-of-service.md](terms-of-service.md) | <https://account.chatwithai.icu/legal/terms> |

App 内「隐私政策」「服务条款」两个入口与 App Store Connect 的 Privacy Policy URL / EULA 链接都指向
上面两条。改这里的文件等于改线上页面，改完要跟着部署 Worker。

## 联系邮箱：{{CONTACT_EMAIL}} 是占位符，不是地址

两份文件里所有联系邮箱都写成字面量 {{CONTACT_EMAIL}}，一个花括号都不少。发布时由**拥有 Cloudflare
账号的人**把它作为 Worker 的 CONTACT_EMAIL 变量（或 secret）配置进去，服务端渲染时替换成真实邮箱：

1. 在 Worker（account.chatwithai.icu 那个）的变量里加 CONTACT_EMAIL，值填真实可收信的地址；
   不想让它进仓库或进 Cloudflare 的版本记录，就用 secret 而不是普通变量。
2. 重新部署 Worker。
3. 打开两个法律页，确认页面上不再出现 {{CONTACT_EMAIL}} 字面量，而是真实邮箱。

这一步不在本仓库的代码里，也不由脚本完成：地址属于账号持有人的事实，替别人编一个地址写进法律文案
是错的。在配置完成之前，这两页**不应该对外发布**——页面上会露出花括号原文。

同一个地址也要填进 App Store Connect → App 信息 → App Review Information 的联系邮箱，以及
[docs/app-review-notes.md](../app-review-notes.md) 里那个「待填」。

## 还需要账号持有人补的事实（都写作「待填」）

这些不是笔误，是必须由运营主体提供、我无法从仓库推出的事实：

| 字段 | 出现在 | 说明 |
|---|---|---|
| 运营主体法定名称 | 隐私政策 §1、§12；服务条款 §12 | 谁在法律上对上架负责 |
| 注册地址 / 邮寄地址 | 隐私政策 §1、§12；服务条款 §12 | 欧盟与英国通常要求可联系的实体地址 |
| 托管区域 | 隐私政策 §5 | Cloudflare D1 的实际数据所在区域 |
| 审计日志保留期限 | 隐私政策 §6 | 与真实运维策略一致 |
| 答复时限（天） | 隐私政策 §7 | 承诺出去就要做到，别写没把握的数字 |
| 适用法域与管辖地 | 服务条款 §10 | 两条：适用哪国法律、争议在哪个法院 |

## 与产品契约的关系

价格、试用、档位差异、删除账号的行为都以 [docs/account-and-subscription.md](../account-and-subscription.md)
为准；这里只负责把它们写成法律语言。契约改了档位或试用规则，这两份文件要一起改。

最后更新：2026-10-23。
