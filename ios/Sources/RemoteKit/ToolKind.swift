import Foundation

public enum ToolKind: String, Codable, Sendable, CaseIterable {
  case command, code, read, readImage, edit, write, search, findFiles, webSearch, question, todos, skill, subagent
  case image, jobOutput, jobList, other
  public init(toolName: String) {
    switch toolName {
    case "bash", "win_bash", "bash_persistent", "pwsh", "pwsh_persistent": self = .command
    case "run_code", "code_run": self = .code
    case "read": self = .read
    case "read_image": self = .readImage
    case "edit", "apply_patch", "str_replace_editor": self = .edit
    case "write": self = .write
    case "grep": self = .search
    case "glob": self = .findFiles
    case "web_search", "advanced_search", "multi_search", "research": self = .webSearch
    case "ask_user_question": self = .question
    case "todo_write": self = .todos
    case "skill": self = .skill
    case "subagent": self = .subagent
    case "codex_image_generate", "antigravity_image_generate": self = .image
    case "job_output": self = .jobOutput
    case "job_list": self = .jobList
    default: self = .other
    }
  }
  public init(from decoder: Decoder) throws {
    let raw = try decoder.singleValueContainer().decode(String.self)
    self = ToolKind(rawValue: raw) ?? .other
  }
  public var label: String {
    switch self {
    case .command: "Run command"
    case .code: "Code"
    case .read: "Read"
    case .readImage: "Read image"
    case .edit: "Edit"
    case .write: "Write"
    case .search: "Search"
    case .findFiles: "Find files"
    case .webSearch: "Search web"
    case .question: "Question"
    case .todos: "Todo list"
    case .skill: "Skill"
    case .subagent: "Subagent"
    case .image: "Generate image"
    case .jobOutput: "Read output"
    case .jobList: "List jobs"
    case .other: "Tool"
    }
  }
  public var symbol: String {
    switch self {
    case .command, .code: "terminal"
    case .read, .readImage: "doc.text"
    case .edit, .write: "square.and.pencil"
    case .search, .findFiles: "magnifyingglass"
    case .webSearch: "globe"
    case .question: "questionmark.bubble"
    case .todos: "checklist"
    case .skill: "book"
    case .subagent: "person.2"
    case .image: "photo"
    case .jobOutput: "text.alignleft"
    case .jobList: "list.bullet.rectangle"
    case .other: "wrench.and.screwdriver"
    }
  }
}
