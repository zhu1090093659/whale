# Agent Note: Server 里没有读者的导出与不可达分支

Status: implemented

## Problem

`Server/` 是一个 Cloudflare Worker，入口链是 `src/index.ts` 到 `src/routes.ts` 再到各模块（[Server/README.md](../../../../Server/README.md) :53-56）。沿着这条链复算，[Server/go/internal/store/store.go](../../../../Server/go/internal/store/store.go) 与 [Server/go/internal/api/admin.go](../../../../Server/go/internal/api/admin.go) 里有四处没有任何读者或任何可达路径。下文引用的行号都是删除前的行号。

- db.ts :243-245 的 `export function unauthorized()`：全仓调用形态零命中（`grep -rn unauthorized( Server` 只有这一行；其余命中都是 `new ApiError(401, "unauthorized")` 里的 code 字符串）。
- db.ts :44-54 的 `export interface SubscriptionRow`：全仓只有声明行命中，没有任何变量、参数或返回值被标注成这个类型。`subscriptions` 表的实际读写都用内联 SQL 手写列名（[Server/go/internal/api/appstorenotify.go](../../../../Server/go/internal/api/appstorenotify.go) :80-95、[Server/go/internal/api/appstoreapi.go](../../../../Server/go/internal/api/appstoreapi.go) :28-32 与 :48-59）。
- db.ts :233-236 的 `sha256HexLocal`：与 [Server/go/internal/api/json.go](../../../../Server/go/internal/api/json.go) :37-40 的 `sha256Hex` 是同一段实现（`crypto.subtle` 的 SHA-256 转小写十六进制），两份都只在 db.ts 里被调用（:222 与 :239）。util 的那份有测试覆盖（[Server/go/internal/api/apple_test.go](../../../../Server/go/internal/api/apple_test.go) 三处命中），本地这份没有；改会话 token 的哈希实现时，改一份不会影响另一份。
- admin.ts :137 的 `next === "free" ? "admin" : "admin"`：两个分支同值，这个三元不做任何选择。同一类的还有 db.ts :166 的 `current?.source === "admin" ? "admin" : "none"`——它的 `"admin"` 分支在调用点不可达：:167-170 已经用早返回拦下「`best === "free"` 且 `current.source === "admin"`」这一情形（注释写着「管理页手工授予的档位不因 Apple 通知回落」），所以 :171 的 `grantEntitlement` 只可能拿到 `"none"` 或 `"appstore"`。

代价：`unauthorized()` 看起来是本仓统一的 401 构造器，一个读者要花一次全仓搜索才知道它没有调用点；`sha256HexLocal` 把「会话 token 怎么哈希」这条事实存成两份实现；那两处三元把「admin 档位不被 Apple 通知覆盖」这条规则同时写在早返回与 source 计算里，哪天有人删掉早返回，source 会静默变成 `"admin"`，而 `grantEntitlement` 会写进一条本该由管理页独占的权益。

归属者：db.ts 是数据访问，admin.ts 是管理页动作。契约 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md) 管的是 API 形状与 D1 表结构；以上四处既不是响应字段也不是表的列，所以都不在契约表面上。

## Decision

- db.ts 的 `unauthorized()` 删除。它随身的 `import { ApiError } from "./json.ts"` 也一起删掉：`ApiError` 在这个文件里只被这一个函数引用，留着就是一条新的无用导入。
- db.ts 的 `SubscriptionRow` 接口删除。subscriptions 表的读写照旧走内联 SQL，这次不引入带类型的访问器。
- db.ts 的 `sha256HexLocal` 删除，改从 util.ts 引入 `sha256Hex`；`createSession`（原 :222）与 `findSessionByToken`（原 :239）两处调用点位置与语义不变，只把标识符换成 `sha256Hex`。会话 token 仍以 sha256 小写十六进制入库，实现只剩一份，就是有测试覆盖的那份。
- admin.ts 的改档写入把 `next === "free" ? "admin" : "admin"` 收成常量 `"admin"`；db.ts 计算 source 的那一行收成 `best === "free" ? "none" : "appstore"`。「admin 档位」这一情形此后只由紧邻的早返回拥有。
- db.ts 从 245 行降到 223 行。

## Alternatives considered

- **留着 `unauthorized()` 备用**：它只是 `new ApiError(401, "unauthorized")` 的 8 行包装，需要时写回是一行改动；留着就要每个读者再证明一次它没人用。落选。
- **保留 `SubscriptionRow` 当作 subscriptions 表的类型**：没有任何函数签名用它，SQL 仍手写列名，接口既不约束调用方也不被调用方使用。让类型真正生效是另一件事（把内联 SQL 换成带类型的访问器），不在本次范围。落选。
- **只合并 `sha256HexLocal`，另外三处不动**：同一文件、同一次验证，拆开只多一次编辑与一次回归跑。落选。
- **把两处三元改写成注释解释意图**：注释不消除重复事实，「早返回」与「source 计算」之间的隐含依赖仍然只写在代码形状里。落选。
- **顺手把 `rank()`、`bearerToken()`、`jwkToKey()`、`fmt()` 的 export 一并去掉**：它们确实只有模块内读者，但那是可见性收紧而不是删除，性质不同；一次可验证的删除不该与一次可见性调整混在一起。落选，另开。

## Consequences

- 验收（本轮实跑）：
  - 在被退场的 Worker 实现里（见 git 历史）`grep -rn 'unauthorized(\|SubscriptionRow\|sha256HexLocal'` 零命中。
  - `cd Server && npm test` 绿：6 个测试文件、51 个用例全过（vitest 3.2.7，1.46 s）。`test/session-vault.test.ts` 与 `test/apple-auth.test.ts` 一行未改而通过，会话 token 仍以 sha256 十六进制入库这条事实由它们兜住。
  - `cd Server && npm run typecheck`（`cf workers types && tsc`）exit 0，tsc 无输出。
- 提案期写下的两条风险已消解：`npm test` 与 `npm run typecheck` 这次是真跑的，不再是待执行条件。没有跑的是 `make check` 的整体聚合：本轮可用的结构校验只有一次，结构腿单独跑过并通过；`make test` 那条腿跑的是 `Remote/RemoteKitTests`，与本次只动 `Server/` 的改动无关。
- admin.ts 那一处不再只是「读代码验收」：`test/legal-admin.test.ts` 的「改档与停用」（:157-192）确实 POST 了 `/admin/users/<id>/tier` 并断言 `entitlements.source === "admin"`（:179），所以这处常量收窄有行为测试兜住。提案里「管理页 POST 改档路径没有测试用例覆盖」这句是错的，本记录按实况改写。
- 删掉 `SubscriptionRow` 之后若要做带类型的 subscriptions 访问器，得重新定义一次这个接口（约 10 行）。
- source 收窄后，若将来有人删掉那条早返回，`best === "free"` 时 source 会变成 `"none"` 而不是 `"admin"`：错误方向从「写错权益」变成「标错来源」。可以接受——早返回是这条规则的唯一出口，删它本身就要重新设计这条规则。
- 明确未做：`rank()`、`bearerToken()`、`jwkToKey()`、`fmt()` 的 export 可见性收紧另开一条记录，不与这次可验证的删除混在一起。本记录是新记录，落地前在 `proposed/` 与 `implemented/` 活跃树里搜过同一决策的旧记录，没有需要链接的取代关系。
