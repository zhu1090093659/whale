# Agent Note: Android 文件预览读取不随列表销毁而取消

Status: implemented

## Problem

Android 文件列表中的点击使用列表节点自己的组合作用域发起读取。`preview` 进入加载态后列表节点被移除，作用域随即取消仍在等待宿主回复的 `files.read`，界面永久停在“正在读取文件”。假传输瞬时返回时协程已经结束，旧测试无法发现该竞争。同时工作区页头的长路径允许折成三行，任务与配置页的空状态只按内容宽度居中而在页面中偏左。

## Decision

- 文件与搜索结果的打开操作改用 [FileBrowser](../../../../android/app/src/main/java/dev/dsh/whale/ui/ops/FileOpsScreen.kt) 页面级作用域；该作用域跨越列表与预览的界面替换，只在离开页面时取消。
- `ScopeHeader` 复用 `ListRow` 时把副标题限制为单行并保留省略号；`EmptyState` 先占满可用宽度，再在内部水平居中。
- 为文件读取测试加入可挂起的宿主回复，并直接断言路径文本的布局行数与省略状态、空状态标题相对窗口的水平中心。文件读取沿用[工作区工具与后台运行](../feature/2026-12-29-android-workspace-tools-and-background-runs.md)中的只读 Markdown 渲染流程。

## Alternatives considered

- 把读取包进 `NonCancellable` 会连同用户离开页面的情况一起吞掉取消，并让过期回复继续写回已关闭的预览。
- 只在状态层去掉加载标记或对 Markdown 扩展名特判不能恢复被取消的实际读取，还会掩盖其他文本文件的同一问题。
- 给页头单独复制一个路径视图能改变行数，但会分散本已由 `ListRow` 承担的字重、颜色和溢出规则。

## Consequences

切换进预览不再中断文件读取，离开文件工具页仍会取消在途请求。其他异步界面若也用局部节点作用域发起会改变页面结构的操作，仍需逐处检查作用域寿命。
