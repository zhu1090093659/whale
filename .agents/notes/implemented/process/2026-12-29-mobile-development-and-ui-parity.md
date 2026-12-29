# Agent Note: 将双端功能匹配和 UI 验收写入开发入口

Status: implemented

## Problem

双端分别维护原生界面，现有协议、产品差异和界面规则分散在各模块及历史记录中。只看一端的实现，容易把“有同名方法”误当成“用户能完成同一操作”，也容易为了对齐而把付费规则、推送依赖或界面材质照搬到对端。

## Decision

把双端开发前的对照方法、必须保留的差异、原生组件选用和交付检查集中写在根 [AGENTS.md](../../../../AGENTS.md)。以用户路径和可观察结果作为一致性判据，分别记录有意差异、未完成项和验证范围。

本次是流程约定，不改变[中继与双端产品决策](../feature/2026-12-29-android-relay-policy-and-mobile-parity.md)、[iOS 设计系统](../feature/2026-10-16-liquid-glass-design-system.md)或 [Android 组件约定](../feature/2026-12-25-android-ui-redesign.md)。操作命令仍由[开发指南](../../../../docs/DEVELOPMENT.md)和 [Makefile](../../../../Makefile)维护。

## Alternatives considered

只在两个平台目录各写一份规则，容易让从单端开始的改动漏查对端，且相同条款需要维护两次。要求两端像素和代码结构一致则会破坏原生导航、系统控件和无障碍适配。

## Consequences

功能改动需查另一端，但已有等价行为时不要求制造代码差异。产品边界或共享组件入口变化时，同步校正根指引中的对照表。检查表不替代编译、交互验证或真机证据。
