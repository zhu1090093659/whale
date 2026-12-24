import AppIntents
import Foundation
struct WhaleShortcuts: AppShortcutsProvider {
  static var shortcutTileColor: ShortcutTileColor { .blue }
  static var appShortcuts: [AppShortcut] {
    AppShortcut(
      intent: RunningSessionsIntent(),
      phrases: [
        "\(.applicationName)在跑什么",
        "\(.applicationName)现在在跑什么",
      ],
      shortTitle: "在跑什么",
      systemImageName: "waveform.path.ecg")
    AppShortcut(
      intent: OpenSessionIntent(),
      phrases: [
        "\(.applicationName)打开会话",
        "\(.applicationName)打开",
      ],
      shortTitle: "打开会话",
      systemImageName: "rectangle.stack")
    AppShortcut(
      intent: SendMessageIntent(),
      phrases: [
        "\(.applicationName)发一句话",
        "\(.applicationName)发消息",
      ],
      shortTitle: "发一句话",
      systemImageName: "paperplane")
    AppShortcut(
      intent: StopSessionIntent(),
      phrases: [
        "\(.applicationName)停止运行",
        "\(.applicationName)停下来",
      ],
      shortTitle: "停止运行",
      systemImageName: "stop.circle")
    AppShortcut(
      intent: CreateSessionIntent(),
      phrases: [
        "\(.applicationName)新建会话",
        "\(.applicationName)开一个新会话",
      ],
      shortTitle: "新建会话",
      systemImageName: "plus.bubble")
    AppShortcut(
      intent: ResolveApprovalIntent(),
      phrases: [
        "\(.applicationName)批一次审批",
        "\(.applicationName)批准或拒绝",
      ],
      shortTitle: "批一次审批",
      systemImageName: "checkmark.shield")
    AppShortcut(
      intent: AnswerQuestionIntent(),
      phrases: [
        "\(.applicationName)回答提问",
        "\(.applicationName)回答待答提问",
      ],
      shortTitle: "回答提问",
      systemImageName: "questionmark.bubble")
  }
}
