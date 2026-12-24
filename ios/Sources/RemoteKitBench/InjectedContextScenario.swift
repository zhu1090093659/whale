import Foundation
import RemoteKit

extension Scenarios {
  /// The two questions the page asks of a host-injected block, at the size a real one arrives.
  ///
  /// 用户操作: 长会话滚到一条注入上下文（工作区指令、运行时快照、技能目录）旁边；页面要给它
  ///           折起来的那一行写「多大」，还要在每一行前面标出说话的人。
  /// 工作量: 一条 18.7 KB 的注入正文（外面是 @@<system-reminder>@@ 帧，里面带着被 host 转义的
  ///         闭合标签）: 一次 @@summary@@，一次 @@TranscriptItem.author@@，另加一次 @@parse@@
  ///         作为对照。
  /// 计时区间: @@InjectedContext.summary@@ / @@TranscriptItem.author@@ / @@InjectedContext.parse@@
  ///           各自一次 —— 就是读点 @@Remote/App/SessionDetailView.swift@@ 每行每遍问的那两件事。
  /// 排除了什么: 正文与行的构造、那一份已经解析好的 @@InjectedContext@@（在启动时钟之前建好）、
  ///             1 次不计数 warm-up、聚合与打印。
  ///
  /// @@author@@ 那一列在修复前后调的是同一个公开属性: 以前它整段 @@parse@@ 一遍（为了回答一个
  /// 布尔值），后来它问的是 @@InjectedContext.isInjected@@。@@parse@@ 那一列两版都一样，用来
  /// 证明 fixture 没变。
  static func injectedContext() -> PathReport {
    var report = PathReport(
      title: "路径 8 · 注入上下文（无头代理）",
      userAction: "长会话里滚动到一条注入上下文旁边；折叠行要写它多大，每一行还要标出说话的人",
      workload: "一条 18.7 KB 的注入正文：一次 summary、一次 row.author、一次 parse（对照）",
      timedRegion: "InjectedContext.summary / TranscriptItem.author / InjectedContext.parse 各一次",
      excluded: "正文与行的构造、解析好的 InjectedContext、1 次不计数 warm-up、聚合与打印",
    )

    let framed = Fixtures.injectedBody(bytes: 18_700, escapedClose: true)
    let parsed = InjectedContext.parse(framed, sourceKind: "user")
    let row = TranscriptItem(kind: .user, text: framed, sourceKind: "user")
    let person = TranscriptItem(kind: .user, text: "你自己写的一句话", sourceKind: "user")
    let notes = [
      "bodyBytes=\(framed.utf8.count)",
      "kind=\(parsed.map { $0.kind.rawValue } ?? "-")",
      "summary=\(parsed?.summary ?? "-")",
    ]

    let summary = measure(prepare: { parsed }) { state in
      _ = state?.summary
    }
    report.auxiliary.append(Series(
      scenario: "context-summary", scale: "18.7KB", samples: summary.samples, notes: notes))

    let author = measure(prepare: { row }) { state in
      _ = state.author
    }
    report.auxiliary.append(Series(
      scenario: "context-author", scale: "18.7KB", samples: author.samples,
      notes: notes + ["author=\(row.author)"] ))

    let parse = measure(prepare: { framed }) { state in
      _ = InjectedContext.parse(state, sourceKind: "user")
    }
    report.auxiliary.append(Series(
      scenario: "context-parse", scale: "18.7KB", samples: parse.samples, notes: notes))

    let personAuthor = measure(prepare: { person }) { state in
      _ = state.author
    }
    report.auxiliary.append(Series(
      scenario: "person-author", scale: "18B", samples: personAuthor.samples,
      notes: ["author=\(person.author)"]))
    report.diagnostics.append(
      "一行的成本: 摘要 \(String(format: "%.4f", Stats.median(summary.samples))) ms，"
        + "作者判定 \(String(format: "%.4f", Stats.median(author.samples))) ms，"
        + "整段 parse \(String(format: "%.4f", Stats.median(parse.samples))) ms。"
        + "作者判定与整段 parse 的差，就是「只问是不是注入」省下来的那份正文拷贝；"
        + "摘要那一列在修复前的实现里把正文走了两遍。"
    )
    return report
  }
}

extension Fixtures {
  /// 一条注入正文，撑到大约 @@bytes@@ 个 UTF-8 字节，外面是 @@<system-reminder>@@ 帧。
  ///
  /// @@escapedClose@@ 为真时每 50 段夹一个被 host 转义的闭合标签 —— 那正是 @@unescaped@@
  /// 要还原的情形，也是它唯一需要真的复制正文的情形。
  static func injectedBody(bytes: Int, escapedClose: Bool) -> String {
    var body = "The following workspace instructions apply to this session.\n\n"
    var index = 0
    while body.utf8.count < bytes {
      body += "## 第 \(index) 段: 这是一行说明，长度与真注入里的那些行相当，用来把正文撑到 \(bytes) 字节。\n"
      if escapedClose, index % 50 == 0 {
        body += "正文里出现的闭合标签被 host 转义成 <\\/system-reminder>\n"
      }
      index += 1
    }
    return "<system-reminder>" + body + "</system-reminder>"
  }
}
