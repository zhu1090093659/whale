import SwiftUI
import RemoteKit
struct QuestionCard: View {
  @Environment(AppModel.self) private var model
  let request: QuestionRequest
  var maxHeight: CGFloat?
  @State private var picked: [String: Set<String>] = [:]
  @State private var typed: [String: String] = [:]
  @State private var skipped: Set<String> = []
  @State private var sending = false
  @State private var contentHeight: CGFloat = 0
  @State private var headingHeight: CGFloat = 0
  @State private var progressHeight: CGFloat = 0
  @State private var footerHeight: CGFloat = 0
  @State private var step = 0
  @State private var atBottom = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  init(request: QuestionRequest, maxHeight: CGFloat? = nil) {
    self.request = request
    self.maxHeight = maxHeight
  }
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.m) {
      heading
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { headingHeight = $0 }
      progress
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { progressHeight = $0 }
      scrollableQuestion
      footer
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { footerHeight = $0 }
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .contain)
    .onChange(of: step) {
      contentHeight = 0
      atBottom = false
    }
  }
  private var heading: some View {
    HStack(spacing: DS.Space.s) {
      DSGlyph(.chatBubbleQuestion, size: 17).foregroundStyle(DSStatusRole.accent.color).accessibilityHidden(true)
      Text(request.isContinued ? String(localized: "The host moved on") : String(localized: "Waiting on you"))
        .font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
      Spacer(minLength: DS.Space.s)
      DSIconButton(icon: .xmark, accessibilityLabel: "Close the question card") { model.store.hideQuestion(request) }
      .disabled(sending)
    }
  }
  private var progress: some View {
    HStack(spacing: DS.Space.s) {
      Text("Question \(step + 1) of \(request.questions.count)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
        .monospacedDigit()
      Spacer(minLength: 0)
    }
    .accessibilityElement(children: .combine)
  }
  private var scrollableQuestion: some View {
    ScrollView(.vertical) {
      if request.questions.indices.contains(step) {
        let question = request.questions[step]
        VStack(alignment: .leading, spacing: DS.Space.s) {
          questionText(question)
          if skipped.contains(question.id) { skipNote }
          if !question.options.isEmpty { options(question) }
          field(question)
        }
        .dsLeading()
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { contentHeight = $0 }
      }
    }
    .scrollBounceBehavior(.basedOnSize).frame(height: resolvingHeight)
    .onScrollGeometryChange(for: Bool.self) { geometry in
      geometry.contentOffset.y + geometry.containerSize.height
        >= geometry.contentSize.height - 2
    } action: { _, isAtBottom in
      atBottom = isAtBottom
    }
    .overlay(alignment: .bottom) { bottomFade }
  }
  @ViewBuilder private var bottomFade: some View {
    if showsBottomFade {
      LinearGradient(colors: [DSColor.surface1.opacity(0), DSColor.surface1.opacity(0.92)], startPoint: .top, endPoint: .bottom)
      .frame(height: DS.Space.xl).allowsHitTesting(false).accessibilityHidden(true).transition(.opacity)
    }
  }
  private var showsBottomFade: Bool {
    guard let resolvingHeight else { return false }
    return contentHeight > resolvingHeight + 1 && !atBottom
  }
  private var chromeHeight: CGFloat? {
    guard headingHeight > 0, progressHeight > 0, footerHeight > 0 else { return nil }
    return headingHeight + progressHeight + footerHeight + DS.Space.m * 5
  }
  private var resolvingHeight: CGFloat? {
    guard contentHeight > 0 else { return nil }
    guard let maxHeight, let chromeHeight else { return contentHeight }
    return min(contentHeight, max(0, maxHeight - chromeHeight))
  }
  private var skipNote: some View {
    Label {
      Text("Skipped. Picking an option or typing an answer reopens it.")
    } icon: { DSGlyph(.undo, size: 15) }
      .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).labelStyle(.titleAndIcon).dsMultiline()
  }
  private func questionText(_ question: RemoteQuestion) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      if let header = question.header, !header.isEmpty {
        Text(header.uppercased()).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
      Text(question.question).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).dsMultiline()
      if let detail = question.detail, !detail.isEmpty {
        Text(detail).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
      }
    }
  }
  private func options(_ question: RemoteQuestion) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      ForEach(question.options, id: \.label) { option in
        let isPicked = picked[question.id]?.contains(option.label) ?? false
        Button {
          toggle(option.label, in: question)
        } label: {
          HStack(alignment: .top, spacing: DS.Space.s) {
            DSGlyph(isPicked ? .checkCircle : .circle, size: 17)
              .foregroundStyle(isPicked ? DSStatusRole.accent.color : DSColor.tertiaryLabel).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: DS.Space.xxs) {
              Text(option.label).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).multilineTextAlignment(.leading)
              if let description = option.description, !description.isEmpty {
                Text(description).font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel)
                  .multilineTextAlignment(.leading)
              }
            }
            Spacer(minLength: 0)
          }
          .frame(minHeight: DS.Metric.tapTarget, alignment: .top).contentShape(Rectangle())
        }
        .buttonStyle(.plain).disabled(sending).accessibilityLabel(option.label)
        .accessibilityAddTraits(isPicked ? .isSelected : [])
      }
    }
  }
  private func field(_ question: RemoteQuestion) -> some View {
    TextField(
      text: Binding(
        get: { typed[question.id] ?? "" },
        set: { text in
          typed[question.id] = text
          if !text.isEmpty { skipped.remove(question.id) }
        }
      ),
      prompt: Text(placeholder(for: question))
        .foregroundStyle(DSColor.secondaryLabel),
      axis: .vertical
    ) { EmptyView() }
    .textFieldStyle(.plain).accessibilityLabel(placeholder(for: question)).font(DS.Typography.l2)
    .foregroundStyle(DSColor.onSurface).disabled(sending).padding(DS.Space.s)
    .background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous))
  }
  private var footer: some View {
    HStack(spacing: DS.Space.s) {
      if step > 0 {
        DSActionButton(title: "Back", role: .secondary, onGlass: true) { turn(to: step - 1) }
        .disabled(sending)
      }
      DSActionButton(title: "Skip", role: .secondary, onGlass: true) { skipCurrent() }
      .disabled(sending).accessibilityLabel(String(localized: "Skip this question"))
      .accessibilityHint(String(localized: "Sends it as an empty answer"))
      if isLastQuestion {
        DSActionButton(
          title: request.isContinued ? "Send answer" : "Answer",
          role: .primary,
          icon: canSend ? nil : .lock,
          isLoading: sending,
          onGlass: true
        ) { send() }
        .disabled(!canSend)
      } else {
        DSActionButton(title: "Next", role: .primary, icon: currentIsAnswered ? nil : .lock, onGlass: true) {
          turn(to: step + 1)
        }
        .disabled(sending || !currentIsAnswered)
      }
      if request.isContinued {
        Text("A late answer arrives as a new turn.").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
      }
    }
  }
  private var isLastQuestion: Bool { step >= request.questions.count - 1 }
  private var canSend: Bool { everyQuestionAnswered && !sending }
  private func placeholder(for question: RemoteQuestion) -> String {
    question.options.isEmpty
      ? String(localized: "Your answer")
      : String(localized: "Something else")
  }
  private var currentQuestion: RemoteQuestion? { request.questions.indices.contains(step) ? request.questions[step] : nil }
  private var currentIsAnswered: Bool {
    guard let currentQuestion else { return false }
    return answer(for: currentQuestion) != nil
  }
  private func turn(to index: Int) {
    let clamped = min(max(index, 0), request.questions.count - 1)
    guard clamped != step else { return }
    withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { step = clamped }
  }
  private func skipCurrent() {
    guard let question = currentQuestion else { return }
    picked[question.id] = []
    typed[question.id] = ""
    skipped.insert(question.id)
    if isLastQuestion {
      send()
    } else { turn(to: step + 1) }
  }
  private func toggle(_ label: String, in question: RemoteQuestion) {
    skipped.remove(question.id)
    var set = picked[question.id] ?? []
    if question.multiSelect {
      if set.contains(label) {
        set.remove(label)
      } else { set.insert(label) }
    } else {
      set = [label]
      typed[question.id] = ""
    }
    picked[question.id] = set
    guard !question.multiSelect, !isLastQuestion else { return }
    let scheduledFrom = step
    Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(260))
      guard step == scheduledFrom, !sending else { return }
      turn(to: step + 1)
    }
  }
  private func answer(for question: RemoteQuestion) -> QuestionAnswer? {
    if skipped.contains(question.id) { return QuestionAnswer(id: question.id) }
    let text = (typed[question.id] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    let chosen = orderedPicks(for: question)
    if question.multiSelect {
      guard !chosen.isEmpty || !text.isEmpty else { return nil }
      return QuestionAnswer(id: question.id, selected: chosen, custom: text.isEmpty ? nil : text)
    }
    guard !text.isEmpty || !chosen.isEmpty else { return nil }
    if !text.isEmpty { return QuestionAnswer(id: question.id, selected: [], custom: text) }
    return QuestionAnswer(id: question.id, selected: chosen, custom: nil)
  }
  private func orderedPicks(for question: RemoteQuestion) -> [String] {
    let set = picked[question.id] ?? []
    return question.options.map(\.label).filter { set.contains($0) }
  }
  private var everyQuestionAnswered: Bool {
    request.questions.allSatisfy { answer(for: $0) != nil }
  }
  private func send() {
    let answers = request.questions.compactMap { answer(for: $0) }
    guard answers.count == request.questions.count else { return }
    sending = true
    Task {
      await model.store.answerQuestion(request, answers: answers)
      sending = false
    }
  }
}
