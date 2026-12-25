# Agent Note: 安卓会话与看板补全中文显示

Status: implemented

## Problem

界面静态文案虽然在 `values` 与 `values-zh-rCN` 中已有成对资源，但会话操作菜单和看板卡片仍把领域层的英文值直接画出来。真机上会话菜单的归档项是 `Archive…`，`Copy Session ID`、运行中归档提示也仍是英文；看板列头、权限、计划状态和计划摘要则来自 `BoardColumn.title`、`OrchestrationText` 等固定英文，没有经过中文资源。只检查资源文件是否成对发现不了这类绕过资源的问题。

## Decision

沿用账号与小队已有的显示期翻译方式，保留领域值和协议语义不变，只在 Compose 显示边界转成资源。新增 `SessionUiText.kt`，按 `RosterRowAction` 对应标题本地化置顶、重命名、衍生会话、归档、运行中归档、复制会话 ID；归档确认说明和空名称提示也走中英资源。新增 `OrchestrationUiText.kt`，本地化看板列名、权限名称、计划启用/结束/耗尽状态、单次/每日/每周/Cron 摘要、星期及运行预算；卡片和编辑表单都改调用这些函数。

补齐会话归档运行中操作、复制会话 ID、归档确认说明、名称必填等资源，并补齐看板列、权限、计划状态、星期与预算的中英资源。`LocalizationResourcesTest` 校验默认资源与简体中文资源的键完全一致、除品牌名、示例地址和 Cron 技术名外不存在未翻译的同值项，并断言本次发现的归档菜单与看板列、权限、每周摘要确为中文。

## Alternatives considered

<!-- agent-note-format: alternatives-not-recorded (pre-format Agent Note) -->

## Consequences

领域单测和协议字段仍看到原英文值；中文设备只在这些值的显示位置翻译。后续新增资源若漏掉中文会被键集测试拦住，但直接新增硬编码英文仍需代码审查发现。来自宿主的任意自由文本错误保留原文，不伪造翻译。安卓全量 182 项单测通过，Lint 无错误，Debug APK 重新构建；真机菜单截图尚未补。
