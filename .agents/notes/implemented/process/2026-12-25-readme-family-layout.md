# Agent Note: 文档统一版式，并清掉失效的说明

Status: implemented

## Problem

根 README 一开头就是平台状态表和协议细节，第一次来的人要读很久才知道能做什么、怎么装。各目录的 README 写法各不相同：有的没有标题说明，有的直接从文件清单开始。同一生态的 `dsh-web` 插件 README 已有稳定的版式，两边放在一起看不出是一家。

核对时还发现一批内容已经失效：开发指南仍以退役的根包和 `Remote/` 目录为主线，列出 Makefile 里不存在的 `make deps`、`make build`、`make smoke`；iOS README 用一整节说明不存在的 `make bench-ui`，列出的 DEBUG 启动参数大多已从源码中删除；服务端 README 有一批反引号被替换成了别的符号。

## Decision

- 对外的 README 统一按 `dsh-web` 插件的版式：一行定位标题、徽章、居中标语、介绍加三条要点，然后是功能、快速开始、配置、架构、安全、已知限制和许可证。没有内容的小节不写。
- 根 README 改为产品入口：按场景索引、功能、三步上手、兼容性、常见问题、已知限制和文档表。构建与签名细节移到平台指南，根 README 只链接。中英两份逐行镜像。
- 截图由 `ScreenRenderTest` 用示例数据渲染，中英各一套，放在 `docs/screenshots/android/`，图注写明不是手机截屏。
- 命令、路径、启动参数和环境变量逐项对照源码与 Makefile，失效的删除或改正。`docs/DEVELOPMENT.md` 按现状重写；iOS README 里夹杂的中文章节译成英文。
- `docs/README.md` 把现行文档与历史记录分开，并说明历史记录里的命令可能失效。

协议、账号契约、法律正文、审核材料、方案与验收记录不改版式：前几类的措辞本身就是约定，后几类是当时的快照。

## Alternatives considered

- **只换页头，不动正文：** 改动最小，但会把已经失效的命令包装得更像现行说明。
- **给每份 README 都做中英两份：** 与 `dsh-web` 的包一致，但仓库约定只有根 README 双语，翻倍的维护量没有对应的读者。
- **用真机截图：** 更有说服力，但手头的截图含真实会话与宿主地址，而且是改版前的界面。
- **保留失效的 iOS 启动参数说明并标注「已移除」：** 历史在 git 里可以查到，留在指南里只会让人继续尝试。

## Consequences

- 界面大改后要重新渲染并替换截图。英文图来自一份临时的英文测试副本，没有入库，重做时需要再翻译一次示例数据。
- 核对时发现的 `make measure-device` 失效参数另行处理，见[测量通道改用现有的打开链接入口](../bug-fix/2026-12-25-measure-lane-opens-session-by-link.md)。
- `docs/FEATURES.md` 与 `docs/ARCHITECTURE.md` 只换了页头并修正核对到的错误，正文没有逐句复核。
- 版式没有机械门禁；`make structure` 只检查相对链接是否存在，不检查锚点。
