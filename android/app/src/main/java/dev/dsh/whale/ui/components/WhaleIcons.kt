package dev.dsh.whale.ui.components

import androidx.compose.ui.graphics.vector.ImageVector
import com.composables.icons.lucide.*

/** Every glyph the app draws, by meaning. One outline family throughout; state is carried by tint, never by a filled twin. */
internal object WhaleIcons {
    // Navigation
    val Sessions: ImageVector get() = Lucide.MessagesSquare
    val Tasks: ImageVector get() = Lucide.ListTodo
    val Agents: ImageVector get() = Lucide.Bot
    val Team: ImageVector get() = Lucide.UsersRound
    val Settings: ImageVector get() = Lucide.Settings
    val Back: ImageVector get() = Lucide.ArrowLeft
    val Close: ImageVector get() = Lucide.X
    val Forward: ImageVector get() = Lucide.ChevronRight
    val Down: ImageVector get() = Lucide.ChevronDown
    val Up: ImageVector get() = Lucide.ChevronUp
    val Switch: ImageVector get() = Lucide.ChevronsUpDown
    val External: ImageVector get() = Lucide.ArrowUpRight
    val Download: ImageVector get() = Lucide.Download

    // Actions
    val Add: ImageVector get() = Lucide.Plus
    val Compose: ImageVector get() = Lucide.SquarePen
    val Search: ImageVector get() = Lucide.Search
    val Options: ImageVector get() = Lucide.SlidersHorizontal
    val More: ImageVector get() = Lucide.Ellipsis
    val Refresh: ImageVector get() = Lucide.RefreshCw
    val Edit: ImageVector get() = Lucide.Pencil
    val Copy: ImageVector get() = Lucide.Copy
    val Wrap: ImageVector get() = Lucide.WrapText
    val Delete: ImageVector get() = Lucide.Trash2
    val Archive: ImageVector get() = Lucide.Archive
    val Restore: ImageVector get() = Lucide.ArchiveRestore
    val Pin: ImageVector get() = Lucide.Pin
    val Unpin: ImageVector get() = Lucide.PinOff
    val Fork: ImageVector get() = Lucide.GitFork
    val Run: ImageVector get() = Lucide.Play
    val Stop: ImageVector get() = Lucide.Square
    val Send: ImageVector get() = Lucide.ArrowUp
    val Attach: ImageVector get() = Lucide.Plus
    val SignOut: ImageVector get() = Lucide.LogOut

    // States
    val Check: ImageVector get() = Lucide.Check
    val Completed: ImageVector get() = Lucide.CircleCheck
    val Pending: ImageVector get() = Lucide.Circle
    val Info: ImageVector get() = Lucide.Info
    val Notifications: ImageVector get() = Lucide.Bell
    val Warning: ImageVector get() = Lucide.TriangleAlert
    val Error: ImageVector get() = Lucide.CircleAlert
    val Queued: ImageVector get() = Lucide.Clock
    val Waiting: ImageVector get() = Lucide.MessageCircleQuestion
    val Schedule: ImageVector get() = Lucide.CalendarClock
    val Empty: ImageVector get() = Lucide.Inbox
    val Offline: ImageVector get() = Lucide.WifiOff

    // Agent work
    val Thought: ImageVector get() = Lucide.Brain
    val Command: ImageVector get() = Lucide.SquareTerminal
    val Code: ImageVector get() = Lucide.FileCode
    val ReadFile: ImageVector get() = Lucide.FileText
    val EditFile: ImageVector get() = Lucide.FilePen
    val WriteFile: ImageVector get() = Lucide.FilePlus
    val FindFile: ImageVector get() = Lucide.FolderSearch
    val Web: ImageVector get() = Lucide.Globe
    val Image: ImageVector get() = Lucide.Image
    val Todos: ImageVector get() = Lucide.ListChecks
    val Skill: ImageVector get() = Lucide.Sparkles
    val Tool: ImageVector get() = Lucide.Wrench
    val Jobs: ImageVector get() = Lucide.Activity
    val Context: ImageVector get() = Lucide.Layers

    // Objects
    val Session: ImageVector get() = Lucide.MessageSquare
    val Agent: ImageVector get() = Lucide.Bot
    val Folder: ImageVector get() = Lucide.Folder
    val Turn: ImageVector get() = Lucide.ListTree
    val Thread: ImageVector get() = Lucide.GitBranch
    val Label: ImageVector get() = Lucide.Tag
    val Model: ImageVector get() = Lucide.Cpu
    val Permission: ImageVector get() = Lucide.Shield
    val Effort: ImageVector get() = Lucide.Gauge
    val Person: ImageVector get() = Lucide.UserRound
    val Plan: ImageVector get() = Lucide.CreditCard
    val Vault: ImageVector get() = Lucide.KeyRound
    val Server: ImageVector get() = Lucide.Server
    val Host: ImageVector get() = Lucide.Laptop
    val Link: ImageVector get() = Lucide.Plug
    val Unlink: ImageVector get() = Lucide.Unplug
    val QrCode: ImageVector get() = Lucide.ScanQrCode
    val Log: ImageVector get() = Lucide.ScrollText
    val Legal: ImageVector get() = Lucide.FileText
    val Review: ImageVector get() = Lucide.ClipboardCheck
    val Subtask: ImageVector get() = Lucide.CornerDownRight
    val Github: ImageVector get() = Lucide.Github
    val Apple: ImageVector get() = Lucide.Apple
}
