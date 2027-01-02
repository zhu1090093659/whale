package dev.dsh.whale.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.dsh.whale.CoreContainer
import dev.dsh.whale.PairingAttemptHooks
import dev.dsh.whale.PairingAttemptTest
import dev.dsh.whale.account.AccountSession
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.AccountVault
import dev.dsh.whale.account.HostQuota
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.ServiceAddressStore
import dev.dsh.whale.account.ServiceAddressVault
import dev.dsh.whale.account.ServiceAddresses
import dev.dsh.whale.core.ActiveRoute
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.RouteMode
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.host.HostAggregateSummary
import dev.dsh.whale.host.HostPushPreferences
import dev.dsh.whale.host.MultiHostAggregator
import dev.dsh.whale.host.PushQuietHours
import dev.dsh.whale.ops.DiagnosticsOpsStore
import dev.dsh.whale.ops.FakeOpsTransport
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.JobOpsStore
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.orchestration.AgentDirectoryStore
import dev.dsh.whale.orchestration.AgentDirectoryTransport
import dev.dsh.whale.orchestration.BoardCommand
import dev.dsh.whale.orchestration.BoardExecution
import dev.dsh.whale.orchestration.BoardPower
import dev.dsh.whale.orchestration.BoardSchedule
import dev.dsh.whale.orchestration.BoardSnapshot
import dev.dsh.whale.orchestration.BoardStore
import dev.dsh.whale.orchestration.BoardTag
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardTransport
import dev.dsh.whale.orchestration.SquadsStore
import dev.dsh.whale.orchestration.SquadsTransport
import dev.dsh.whale.session.FakeSessionBridge
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.ModelCatalog
import dev.dsh.whale.session.model.ModelChoice
import dev.dsh.whale.session.model.ModelProviderGroup
import dev.dsh.whale.session.model.ModelReasoning
import dev.dsh.whale.session.model.ModelSelection
import dev.dsh.whale.session.model.PermissionCurrent
import dev.dsh.whale.session.model.QuestionOption
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.ReasoningEffort
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.SessionPermissions
import dev.dsh.whale.session.model.SubagentThreads
import dev.dsh.whale.session.model.TaskMessage
import dev.dsh.whale.session.model.ToolCallInput
import dev.dsh.whale.session.model.ToolPresenters
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.UsageTotals
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.team.TeamHubAccount
import dev.dsh.whale.team.TeamHubCredentialVault
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamHubTokens
import dev.dsh.whale.ui.account.AccountSettingsRoute
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.NavEntry
import dev.dsh.whale.ui.components.WhaleBottomBar
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.ops.DiagnosticsOpsScreen
import dev.dsh.whale.ui.ops.FileOpsScreen
import dev.dsh.whale.ui.ops.FileOpsSheet
import dev.dsh.whale.ui.ops.JobOpsScreen
import dev.dsh.whale.ui.ops.OpsPageFrame
import dev.dsh.whale.ui.ops.ScopeHeader
import dev.dsh.whale.ui.ops.TerminalOpsScreen
import dev.dsh.whale.ui.ops.jobSummary
import dev.dsh.whale.ui.orchestration.BoardRoute
import dev.dsh.whale.ui.orchestration.SquadsRoute
import dev.dsh.whale.ui.session.ContextBlockMode
import dev.dsh.whale.ui.session.HostSwitcherSheet
import dev.dsh.whale.ui.session.JobSummaryRow
import dev.dsh.whale.ui.session.ModelSheet
import dev.dsh.whale.ui.session.NewSessionSheet
import dev.dsh.whale.ui.session.SessionDetailPane
import dev.dsh.whale.ui.session.SessionRosterFilter
import dev.dsh.whale.ui.session.SessionRosterPane
import dev.dsh.whale.ui.session.ThreadsSheet
import dev.dsh.whale.ui.session.TranscriptItemCard
import dev.dsh.whale.ui.settings.NotificationOptions
import dev.dsh.whale.ui.settings.FrameLogDialog
import dev.dsh.whale.ui.settings.SettingsHome
import dev.dsh.whale.ui.settings.SettingsHomeState
import dev.dsh.whale.ui.settings.SettingsPage
import dev.dsh.whale.ui.team.TeamRoute
import dev.dsh.whale.ui.theme.WhaleTheme
import dev.dsh.whale.ui.update.UpdateSheet
import dev.dsh.whale.update.ApkInstalling
import dev.dsh.whale.update.AppRelease
import dev.dsh.whale.update.AppReleaseVersion
import dev.dsh.whale.update.ReleaseAsset
import dev.dsh.whale.update.UpdateCheckStatus
import dev.dsh.whale.update.UpdateController
import dev.dsh.whale.update.UpdateOffer
import dev.dsh.whale.update.UpdatePreferences
import dev.dsh.whale.update.UpdateReleaseSource
import dev.dsh.whale.update.UpdateUiState
import java.io.File
import java.security.Provider
import java.security.Security
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws the main pages with Chinese fixtures in both themes. The assertions only catch a page that fails to compose or
 * comes out blank; the PNGs in build/ui-shots are for a person to look at.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
class ScreenRenderTest(private val dark: Boolean) {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val now = System.currentTimeMillis()
    private val minute = 60_000L
    private val sessionStore = SessionStore(bridge = FakeSessionBridge(), scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

    private fun page(tab: Int, bar: Boolean = true, content: @Composable () -> Unit) {
        lateinit var root: View
        rule.setContent {
            root = LocalView.current
            WhaleTheme(darkTheme = dark) { Frame(tab, bar, content) }
        }
        rule.runOnIdle {
            ViewCompat.dispatchApplyWindowInsets(
                root,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 60, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 48))
                    .build(),
            )
        }
    }

    @Composable
    private fun Frame(tab: Int, bar: Boolean, content: @Composable () -> Unit) {
        CompactFrame(
            showBottomBar = bar,
            bottomBar = {
                WhaleBottomBar(
                    listOf(
                        NavEntry("会话", WhaleIcons.Sessions, badge = 1), NavEntry("任务", WhaleIcons.Tasks), NavEntry("智能体", WhaleIcons.Agents),
                        NavEntry("团队", WhaleIcons.Team), NavEntry("设置", WhaleIcons.Settings),
                    ),
                    tab,
                ) {}
            },
        ) { Box { content() } }
    }

    private fun shoot(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread {
            // Sheets, dialogs and menus live in windows of their own, stacked in this order.
            for (view in WindowInspector.getGlobalWindowViews()) {
                val at = IntArray(2).also(view::getLocationOnScreen)
                val canvas = Canvas(bitmap)
                canvas.translate(at[0].toFloat(), at[1].toFloat())
                view.draw(canvas)
            }
        }
        val colors = HashSet<Int>()
        for (y in 0 until bitmap.height step 9) for (x in 0 until bitmap.width step 9) colors += bitmap.getPixel(x, y)
        assertTrue("$name drew only ${colors.size} colours", colors.size > 12)
        val file = File("build/ui-shots/$name-${if (dark) "dark" else "light"}.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun tap(description: String) { rule.onAllNodes(hasContentDescription(description)).onFirst().performClick() }
    private fun tapText(text: String) { rule.onAllNodes(hasText(text)).onFirst().performClick() }
    private fun inActivitySheet(text: String, substring: Boolean = false) = rule.onNode(
        hasText(text, substring = substring) and hasAnyAncestor(hasAnyDescendant(hasText("本轮过程"))),
    )
    private fun awaitText(text: String) {
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    // ---------- Sessions ----------

    private fun session(id: String, title: String, minutesAgo: Long, cwd: String, running: Boolean = false, parent: String? = null) =
        RemoteSession(id, title, (now - minutesAgo * minute).toDouble(), running, cwd = cwd, parentSessionId = parent)

    private val whale = "C:\\Users\\A\\Documents\\ChatGPT\\whale"
    private val dshWeb = "C:\\Users\\A\\Documents\\ChatGPT\\dsh-web"
    private val roster = SessionState(
        link = LinkState.Live(true), paired = true, rosterAsked = true,
        sessions = listOf(
            session("s1", "重构手机端界面与交互", 1, whale, running = true),
            session("s2", "修复看板快照超过 10 MiB 的问题", 24, whale),
            session("s3", "核对依赖许可证", 65, whale, parent = "s1"),
            session("s4", "远程看板插件：只保留一份任务表，并让旧客户端继续可用", 190, dshWeb),
            session("s5", "整理发布说明", 1500, dshWeb),
        ),
        approvals = listOf(ApprovalPrompt("a1", "s2", "运行 git status", "bash")),
    )

    private fun showRoster(state: SessionState) = page(0) {
        SessionRosterPane(sessionStore, state, SessionRosterFilter(), {}, null, {}, {}, {}, {}, { _, _ -> }, {})
    }

    @Test fun hostSwitcherActionsAndCurrentHost() {
        val hosts = listOf("工作站", "MacBook Pro", "Linux").mapIndexed { i, name ->
            PairedHost("h$i", name, "wss://h$i.example", deviceId = "d$i", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        }
        val summaries = hosts.mapIndexed { i, host ->
            HostAggregateSummary.build(host.id, i != 2, if (i == 2) "offline" else "live",
                if (i == 2) emptyList() else roster.sessions, if (i == 0) roster.approvals else emptyList())
        }
        val overview = MultiHostAggregator.overview(summaries)
        var open by mutableStateOf(false)
        var current by mutableStateOf(hosts.first())
        val actions = mutableListOf<String>()
        page(0) {
            SessionRosterPane(sessionStore, roster, SessionRosterFilter(), {}, null, {}, {}, {}, {}, { _, _ -> }, {},
                activeHostName = current.alias, hostAttention = overview.todos.size, onOpenHosts = { open = true })
            if (open) HostSwitcherSheet(hosts, current.id, overview,
                onSelect = { id -> current = hosts.first { it.id == id }; actions.add(id) },
                onAdd = { actions.add("add") }, onInbox = { actions.add("inbox") },
                onManage = { actions.add("manage") }, onDismiss = { open = false })
        }
        shoot("host-home")
        fun show() { tap("当前宿主：${current.alias}，在线"); awaitText("切换宿主") }
        show(); awaitText("1 个待处理"); shoot("host-switcher")
        tapText("MacBook Pro"); rule.waitForIdle()
        assertEquals("h1", current.id)
        show(); tapText("多宿主收件箱")
        show(); tapText("宿主管理")
        show(); tapText("添加宿主")
        rule.runOnIdle { assertEquals(listOf("h1", "inbox", "manage", "add"), actions) }
    }

    @Test fun sessionList() { showRoster(roster); shoot("sessions") }

    @Test fun gatewayFailureShowsHostActionNotPairingOrSocketText() {
        showRoster(roster.copy(link = LinkState.Failed("Expected HTTP 101", 530)))
        rule.onNode(hasText("网关未能建立连接（HTTP 530）", substring = true)).assertIsDisplayed()
        rule.onNode(hasText("重新连接")).assertIsDisplayed()
        rule.onNode(hasText("Expected HTTP 101", substring = true)).assertDoesNotExist()
        shoot("gateway-failure")
    }

    @Config(qualifiers = "en-rUS-w320dp-h568dp-xhdpi")
    @Test fun gatewayRetryOnNarrowScreen() {
        showRoster(roster.copy(link = LinkState.Retrying(3, 5_000, "Expected HTTP 101", 530)))
        rule.onNode(hasText("The gateway could not connect (HTTP 530)", substring = true)).assertIsDisplayed()
        rule.onNode(hasText("Expected HTTP 101", substring = true)).assertDoesNotExist()
        shoot("gateway-retry-en")
    }

    @Config(qualifiers = "en-rUS-w320dp-h568dp-xhdpi")
    @Test fun firstLaunchInEnglish() {
        showRoster(SessionState(authBroken = true, credentialState = dev.dsh.whale.session.model.CredentialState.ABSENT))
        rule.onNode(hasText("Pair")).assertIsDisplayed()
        shoot("first-launch-en")
    }

    @Test fun firstLaunchOffersPairingInsteadOfRetrying() {
        var opened = false
        val state = SessionState(authBroken = true, credentialState = dev.dsh.whale.session.model.CredentialState.ABSENT)
        page(0) {
            SessionRosterPane(sessionStore, state, SessionRosterFilter(), {}, null, {}, {}, { opened = true }, {}, { _, _ -> }, {})
        }
        rule.onNode(hasText("重新连接")).assertDoesNotExist()
        rule.onNode(hasText("配对")).assertIsDisplayed()
        shoot("first-launch")
        tapText("配对")
        rule.runOnIdle { assertTrue(opened) }
    }

    @Test fun sessionOptionsMenu() { showRoster(roster); tap("列表选项"); awaitText("手动排序"); shoot("sessions-options") }

    private val createSessionPreviewState = roster.copy(
        hostCapabilities = setOf(ProtocolV1.Capability.AGENTS, ProtocolV1.Capability.WORKSPACE),
        workspaces = dev.dsh.whale.session.model.WorkspaceList(
            workspaces = listOf(
                dev.dsh.whale.session.model.Workspace("w-whale", whale, "whale"),
                dev.dsh.whale.session.model.Workspace("w-dsh", dshWeb, "dsh-web"),
                dev.dsh.whale.session.model.Workspace("w-archived", "C:\\work\\archived-only", "归档后无活跃会话的工作区"),
            ),
        ),
        agentPresets = dev.dsh.whale.session.model.AgentPresetRoster(
            listOf(
                dev.dsh.whale.session.model.AgentPreset("standard", isDefault = true, name = "标准模式", description = "均衡的工具集与上下文，适合日常编码与问题排查"),
                dev.dsh.whale.session.model.AgentPreset("code", name = "代码模式", description = "侧重仓库检索、代码编写与自动测试验证"),
                dev.dsh.whale.session.model.AgentPreset("minimal", name = "极简模式", description = "精简工具描述，减少上下文占用"),
                dev.dsh.whale.session.model.AgentPreset("review", name = "评审模式", description = "专注代码审查、边界条件与风险核对"),
            ),
        ),
    )

    @Test fun newSession() {
        page(0) { NewSessionSheet(sessionStore, createSessionPreviewState, null, {}, {}, {}, {}) }
        awaitText("新建会话"); shoot("new-session")
    }

    @Test fun createPickerRecoversInPlaceAfterLosingTheHost() {
        val bridge = FakeSessionBridge()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = SessionStore(bridge, scope)
        val capabilities = setOf(ProtocolV1.Capability.AGENTS, ProtocolV1.Capability.WORKSPACE)
        fun connect(preset: String) {
            bridge.enqueue(ProtocolV1.Method.PRESETS_LIST, buildJsonObject {
                put("presets", JsonArray(listOf(buildJsonObject { put("id", preset) })))
            })
            bridge.enqueue(ProtocolV1.Method.WORKSPACE_LIST, buildJsonObject { put("workspaces", JsonArray(emptyList())) })
            bridge.goLive(capabilities = capabilities)
        }
        try {
            bridge.linkFlow.value = LinkState.Connecting
            page(0) {
                val state by store.state.collectAsState()
                NewSessionSheet(store, state, null, {}, {}, {}, {})
            }
            awaitText("连接中")
            rule.onNode(hasText("创建")).assertIsNotEnabled()
            rule.onNode(hasText("agents.v1", substring = true)).assertDoesNotExist()
            assertTrue(bridge.calls.isEmpty())
            rule.runOnIdle { connect("首个预设") }
            awaitText("首个预设")
            rule.onNode(hasText("创建")).assertIsEnabled()
            tapText("预设模式")
            awaitText("选择预设模式")
            rule.runOnIdle {
                bridge.linkFlow.value = LinkState.Retrying(1, 500, "drop")
                bridge.capsFlow.value = emptySet()
            }
            awaitText("重试中")
            rule.onNode(hasText("首个预设")).assertExists()
            rule.runOnIdle { connect("刷新预设") }
            awaitText("刷新预设")
            rule.onNode(hasText("首个预设")).assertDoesNotExist()
            assertEquals(2, bridge.callsTo(ProtocolV1.Method.PRESETS_LIST).size)
        } finally {
            store.stop()
            scope.cancel()
        }
    }

    @Test fun newSessionArchivedOnlyWorkspacePicker() {
        page(0) { NewSessionSheet(sessionStore, createSessionPreviewState, null, {}, {}, {}, {}) }
        awaitText("新建会话")
        tapText("工作区")
        awaitText("选择工作区")
        shoot("new-session-workspaces")
        tapText("归档后无活跃会话的工作区")
        rule.waitUntil(3_000) { rule.onAllNodes(hasText("归档后无活跃会话的工作区")).fetchSemanticsNodes().size == 1 }
        shoot("new-session-archived-picked")
    }

    @Test fun newSessionPresetPicker() {
        page(0) { NewSessionSheet(sessionStore, createSessionPreviewState, null, {}, {}, {}, {}) }
        awaitText("新建会话")
        tapText("预设模式")
        awaitText("跟随宿主默认预设")
        shoot("new-session-presets")
    }

    private fun call(id: String, tool: String, args: String, result: String = "ok", done: Boolean = true, error: Boolean = false) = TranscriptItem(
        TranscriptItem.Kind.TOOL_CALL, args, id = id, callId = id, toolName = tool, turn = 1,
        card = ToolPresenters.card(ToolCallInput(tool, args, result, error, done, null)),
    )

    private val conversation = roster.copy(
        selectedSessionId = "s1", turnRunning = true, historyStatus = HistoryStatus.entries.first { it != HistoryStatus.LOADING }, approvals = emptyList(),
        permissions = SessionPermissions(PermissionCurrent("workspace-write", "工作区写入"), emptyList(), false),
        models = ModelCatalog(ModelSelection("deepseek", "deepseek-chat")),
        transcript = listOf(
            TranscriptItem(TranscriptItem.Kind.USER, "帮我看看会话列表为什么会跳动，并给出修法。", id = "u1", fromPerson = true, turn = 1, time = (now - 9 * minute).toDouble()),
            TranscriptItem(TranscriptItem.Kind.REASONING, "先看连接横幅的高度变化。", id = "r1", turn = 1),
            call("c1", "read", "{\"file_path\":\"ui/session/SessionRosterScreen.kt\"}"),
            call("c2", "grep", "{\"pattern\":\"LinkStatusBanner\"}"),
            call("c3", "bash", "{\"command\":\"./gradlew testDebugUnitTest\"}", result = "1 failed", error = true),
            TranscriptItem(
                TranscriptItem.Kind.ASSISTANT,
                "## 原因\n\n重连时横幅反复出现和消失，把下面的列表**整体推动**。\n\n- 连接状态改放到标题旁，高度固定\n- 只有需要你处理时才显示横幅\n\n```kotlin\nif (!linkNeedsAttention(state)) return\n```\n\n改完后列表不再跳动。",
                id = "m1", seq = 7, turn = 1, time = (now - 7 * minute).toDouble(),
            ),
            TranscriptItem(TranscriptItem.Kind.USER, "好，顺手把测试也修了。", id = "u2", fromPerson = true, turn = 2, time = (now - minute).toDouble()),
            call("c4", "bash", "{\"command\":\"./gradlew testDebugUnitTest\"}", result = "", done = false),
        ),
    )

    private fun showConversation(state: SessionState) = page(0, bar = false) {
        SessionDetailPane(sessionStore, state, "s1", "", {}, ContextBlockMode.FOLDED, {}, {}, {}, {}, {}, {}, {}, null, {})
    }

    @Test fun conversationPage() { showConversation(conversation); shoot("conversation") }

    @Config(qualifiers = "en-rUS-w320dp-h568dp-xhdpi")
    @Test fun conversationReconnectInEnglish() {
        showConversation(conversation.copy(link = LinkState.Connecting, snapshotErrorCode = "transport"))
        rule.onNode(hasText("Reconnecting… Showing saved messages.")).assertIsDisplayed()
        rule.onNode(hasText("Try again")).assertDoesNotExist()
        shoot("conversation-reconnecting-en")
    }

    @Test fun conversationReconnectKeepsRowsWithOneLocalHint() {
        showConversation(conversation.copy(
            link = LinkState.Retrying(1, 500, "bond offline"), snapshotErrorCode = "transport",
            transcriptGap = dev.dsh.whale.session.model.TranscriptGap.ANSWER_DID_NOT_ARRIVE,
        ))
        rule.onNode(hasText("正在重连，暂时显示本地记录。")).assertIsDisplayed()
        rule.onNode(hasText("transport", substring = true)).assertDoesNotExist()
        rule.onNode(hasText("bond offline", substring = true)).assertDoesNotExist()
        rule.onNode(hasText("重试")).assertDoesNotExist()
        rule.onNode(hasText("Try again")).assertDoesNotExist()
        shoot("conversation-reconnecting")
    }

    @Test fun conversationFailureHasOneLocalRetry() {
        showConversation(conversation.copy(snapshotErrorCode = "transport"))
        rule.onNode(hasText("暂时无法同步最新消息，正在显示本地记录。")).assertIsDisplayed()
        rule.onNode(hasText("重试")).assertIsDisplayed()
        rule.onNode(hasText("重新连接")).assertDoesNotExist()
        shoot("conversation-retry")
    }

    @Test fun firstExchangeDoesNotOfferOlderMessagesOnADeepHistoryHost() {
        val bridge = FakeSessionBridge()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = SessionStore(bridge, scope)
        try {
            bridge.enqueue(ProtocolV1.Method.SESSION_SNAPSHOT, json("""
                {"lastSeq":12,"hasMore":false,"turns":[{"entries":[
                  {"seq":8,"type":"user/message","data":{"text":"这是这场会话的第一条消息。","source":{"kind":"user"}}},
                  {"seq":12,"type":"assistant/message","data":{"turn":1,"message":{"content":[{"type":"text","text":"已收到。"}]}}}
                ]}]}
            """))
            bridge.goLive(capabilities = setOf(ProtocolV1.Capability.DEEP_HISTORY))
            runBlocking { store.open("s1") }
            assertEquals(1, bridge.callsTo(ProtocolV1.Method.SESSION_HISTORY_DEEP).size)
            showConversation(store.state.value.copy(sessions = roster.sessions))
            awaitText("这是这场会话的第一条消息。")
            awaitText("已收到。")
            rule.onNode(hasText("加载更早消息")).assertDoesNotExist()
            rule.onNode(hasText("加载全部")).assertDoesNotExist()
            rule.onNode(hasText("正在加载更早的消息")).assertDoesNotExist()
            shoot("conversation-at-start")
        } finally {
            store.stop()
            scope.cancel()
        }
    }

    @Test fun conversationWithUsage() {
        val usage = UsageTotals(
            cumulativeTokens = 338_600_000, cacheReadTokens = 99_000, promptTokens = 100_000,
            contextTokens = 254_400, turnCount = 8, stepCount = 136,
            decodeTokens = 187_000, decodeMilliseconds = 1_000.0,
        )
        showConversation(conversation.copy(usage = usage))
        shoot("conversation-usage")
    }

    @Test fun conversationWithApproval() {
        showConversation(conversation.copy(approvals = listOf(ApprovalPrompt("a2", "s1", "git push origin main", "bash")))); shoot("conversation-approval")
    }

    private val fullMenu get() = conversation.copy(hostCapabilities = setOf(
        ProtocolV1.Capability.QUEUE, ProtocolV1.Capability.SEARCH, OpsCapability.JOBS_OUTPUT,
        OpsCapability.FILES_READ, OpsCapability.TERMINAL, OpsCapability.SCHEDULE,
    ))

    @Test fun conversationMenu() {
        showConversation(fullMenu)
        tap("会话菜单"); awaitText("跳转到指定回合")
        rule.onNode(hasText("归档…")).assertDoesNotExist()
        shoot("conversation-menu")
        tapText("工具"); awaitText("搜索全部会话")
        rule.onNode(hasText("宿主队列")).assertIsDisplayed()
        rule.onNode(hasText("定时任务")).performScrollTo().assertIsDisplayed()
        shoot("conversation-tools")
        tapText("管理"); awaitText("衍生会话")
        rule.onNode(hasText("归档…")).performScrollTo().assertIsDisplayed()
        shoot("conversation-manage")
        tapText("完成"); rule.waitForIdle()
        rule.onNode(hasText("衍生会话")).assertDoesNotExist()
    }

    @Config(qualifiers = "en-rUS-w320dp-h480dp-xhdpi")
    @Test fun conversationMenuFitsShortScreen() {
        showConversation(fullMenu)
        tap("Session menu"); awaitText("Jump to a turn")
        tapText("Tools"); awaitText("Scheduled tasks")
        rule.onNode(hasText("Scheduled tasks")).performScrollTo().assertIsDisplayed()
        shoot("conversation-tools-short-en")
        tapText("Manage"); awaitText("Archive…")
        rule.onNode(hasText("Archive…")).performScrollTo().assertIsDisplayed()
        tapText("Tools"); awaitText("Session files")
        tapText("Session files"); rule.waitForIdle()
        rule.onNode(hasText("Jump to a turn")).assertDoesNotExist()
    }

    @Test fun conversationSingleThoughtAndTrailingAssistantReportsStayVisible() {
        showConversation(workState(
            TranscriptItem(TranscriptItem.Kind.REASONING, "先确认名称和构建号。", id = "r", turn = 1),
            TranscriptItem(TranscriptItem.Kind.ASSISTANT, "本次构建包含 Android 和 iOS 两个平台。", id = "a", turn = 1),
            TranscriptItem(TranscriptItem.Kind.USER, "再帮我检查一下构建结果。", fromPerson = true, id = "b", turn = 2),
            TranscriptItem(TranscriptItem.Kind.ASSISTANT, "我先查看 CI 状态。", id = "progress", turn = 2),
            call("work", "bash", "{}", done = false).copy(turn = 2),
            TranscriptItem(TranscriptItem.Kind.ASSISTANT, "Android 构建已通过。iOS 还在等待可用的构建机器。", id = "final", turn = 2),
        ).afterTurnEnd("s1", false))
        rule.onNode(hasText("我先查看 CI 状态。")).assertIsDisplayed()
        rule.onNode(hasText("先确认名称和构建号。")).assertDoesNotExist()
        rule.onNode(hasText("Android 构建已通过。iOS 还在等待可用的构建机器。")).assertIsDisplayed()
        rule.onNode(spinner).assertDoesNotExist()
        shoot("conversation-folded")
        tap("查看完整过程：思考过程"); awaitText("先确认名称和构建号。")
        tapText("完成"); tap("查看完整过程：运行命令"); awaitText("未收到结果")
        rule.onNode(spinner).assertDoesNotExist()
        tapText("完成"); awaitText("我先查看 CI 状态。")
    }

    private val spinner = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)

    @Test fun conversationEndStopsBothSummaryAndOpenSheetWithoutReopening() {
        val raw = workState(call("single", "bash", "{}", done = false))
        var current by mutableStateOf(raw)
        page(0, bar = false) {
            SessionDetailPane(sessionStore, current, "s1", "", {}, ContextBlockMode.FOLDED, {}, {}, {}, {}, {}, {}, {}, null, {})
        }
        rule.onNode(spinner).assertExists()
        tap("查看完整过程：运行命令"); awaitText("本轮过程")
        rule.runOnIdle { current = raw.afterTurnEnd("s1", false) }
        awaitText("未收到结果")
        rule.onNode(spinner).assertDoesNotExist()
        shoot("conversation-ended")
        tapText("完成"); rule.waitForIdle()
        rule.onNode(spinner).assertDoesNotExist()
    }

    @Test fun ptcSubtoolsStayHiddenUntilTheirCardExpands() {
        val state = conversation.copy(
            turnRunning = true,
            transcript = listOf(
                TranscriptItem(TranscriptItem.Kind.USER, "检查工作区", id = "u1", fromPerson = true, turn = 1),
                TranscriptItem(TranscriptItem.Kind.REASONING, "先检查代码。", id = "r1", turn = 1),
                call("p1", "run_code", "{\"code\":\"await tools.read({ file_path: 'a.kt' })\",\"description\":\"检查代码\"}", result = "", done = false),
                TranscriptItem(TranscriptItem.Kind.REASONING, "再检查目录。", id = "r2", turn = 1),
                call("p2", "code_run", "{\"code\":\"await tools.bash({ command: 'ls' })\",\"description\":\"列出文件\"}"),
            ),
        )
        showConversation(state)
        tap("查看完整过程：运行代码 等 2 项")
        awaitText("本轮过程")
        assertTrue(rule.onAllNodes(hasText("已启动 1 个工具")).fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodes(hasText("a.kt", substring = true)).fetchSemanticsNodes().isEmpty())
        inActivitySheet("检查代码").performClick()
        inActivitySheet("已启动 1 个工具").assertExists()
        inActivitySheet("a.kt", substring = true).assertExists()
        shoot("ptc-expanded")
    }

    private val thought = "接下来核对各线路的重置时间：\n\n10. `workBuddyToSnapshot` 把 `meter.resetsAt` 交给 `formatResetCountdown`，它同时接受秒和毫秒。\n11. `StepCodeQuotaWindow.resetsAt` 是毫秒，**可以直接用**。\n\n```ts\nconst iso = toIso(value)\n```\n\n12. `GLM` 的 `quota.windows[].resetsAt` 还要查 `glm-coding-plan-contracts.ts`。"
    private val listing = "[OBS | tool=code_run | target=Read pool quota helpers | status=ok]\n=== account-quota.ts ===\n" +
        listOf("/**", " * Quota follows the account, so each account card publishes its own snapshot.", " */", "import type { PoolAccountQuotaDto } from '../../shared/account-pool-contracts.ts'", "", "export function quotaResetMs(value: number | null): number | null {", "  if (typeof value !== 'number' || value <= 0) return null", "  return value > 10_000_000_000 ? value : value * 1000", "}")
            .plus((10..40).map { "const line$it = $it" }).mapIndexed { i, line -> "${i + 1}: $line" }.joinToString("\n") + "\n=== summary ===\n4 files read, 0 errors"

    private fun workState(vararg items: TranscriptItem) = conversation.copy(transcript = listOf(TranscriptItem(TranscriptItem.Kind.USER, "检查各线路用量", id = "u1", fromPerson = true, turn = 1), *items))

    @Test fun runningWorkIsOneCardWithALiveThought() {
        showConversation(workState(
            call("w1", "code_run", "{\"code\":\"await tools.read({ file_path: 'a.kt' })\",\"description\":\"Read single-key, Codex, Grok DTO definitions\"}"),
            call("w2", "bash", "{\"command\":\"./gradlew test\"}", result = "", done = false),
            TranscriptItem(TranscriptItem.Kind.REASONING, thought + "\n\n" + thought, id = "live", turn = 1, streaming = true),
        ))
        awaitText("思考过程"); shoot("work-live-inline")
        tap("查看完整过程：运行代码 · 运行命令 等 2 项")
        inActivitySheet("思考过程").assertExists(); shoot("work-running")
    }

    @Test fun settledThoughtReadsAsMarkdown() {
        showConversation(workState(TranscriptItem(TranscriptItem.Kind.REASONING, thought, id = "r1", turn = 1), call("w1", "bash", "{\"command\":\"git status\"}")))
        tap("查看完整过程：运行命令")
        tapText("思考过程"); awaitText("可以直接用")
        assertTrue(rule.onAllNodes(hasText("`GLM`", substring = true)).fetchSemanticsNodes().isEmpty())
        shoot("work-thought")
    }

    @Test fun programOutputIsSplitIntoFilesAndShortened() {
        showConversation(workState(call("w1", "code_run", "{\"code\":\"await tools.read({ file_path: 'packages/web/account-quota.ts' }); await tools.bash({ command: 'git status --short' })\",\"description\":\"读取额度工具\"}", result = listing)))
        tap("查看完整过程：运行代码"); awaitText("本轮过程")
        tapText("读取额度工具"); awaitText("account-quota.ts")
        assertTrue(rule.onAllNodes(hasText("line40", substring = true)).fetchSemanticsNodes().isEmpty())
        shoot("work-code-output")
        tapText("显示全部"); awaitText("line40")
    }

    @Test fun commandAndResultShareOneFrame() {
        showConversation(workState(
            call("w1", "bash", "{\"command\":\"cd android && ./gradlew testDebugUnitTest --tests '*ScreenRenderTest*' --offline\"}", result = "> Task :app:compileDebugKotlin\n\u001b[31m1 test failed\u001b[0m\nexit code: 1", error = true),
            call("w2", "todo_write", "{\"todos\":[{\"content\":\"统一展开样式\",\"status\":\"completed\"},{\"content\":\"补上渲染测试\",\"status\":\"pending\"}]}"),
            call("w3", "bash", "{\"command\":\"sleep 5\"}", result = "", done = false),
        ))
        tap("查看完整过程：运行命令 · 待办清单 等 3 项")
        inActivitySheet("cd android", substring = true).performClick()
        inActivitySheet("1 test failed", substring = true).assertExists()
        inActivitySheet("待办清单").performClick()
        inActivitySheet("补上渲染测试").assertExists()
        shoot("work-command")
    }

    @Test fun liveStepsKeepAnExplicitlyOpenedToolVisibleWhenItFinishes() {
        fun command(done: Boolean) = call("build", "bash", """{"command":"check build"}""",
            result = if (done) "verification passed" else "", done = done)
        var state by mutableStateOf(workState(command(false)))
        page(0, bar = false) {
            SessionDetailPane(sessionStore, state, "s1", "", {}, ContextBlockMode.FOLDED, {}, {}, {}, {}, {}, {}, {}, null, {})
        }
        rule.onNode(hasText("check build")).performClick()
        rule.runOnIdle { state = workState(command(true)).afterTurnEnd("s1", false) }
        rule.onNode(hasText("verification passed", substring = true)).assertExists()
        shoot("work-inline-pinned")
    }

    @Test fun liveStepsStayInABoundedWindowAndCollapseAfterTheLastTool() {
        val steps = (1..9).map { n -> call("t$n", "bash", """{"command":"inspect step $n"}""", done = n < 9) }
        var state by mutableStateOf(workState(*steps.toTypedArray()))
        page(0, bar = false) {
            SessionDetailPane(sessionStore, state, "s1", "", {}, ContextBlockMode.FOLDED, {}, {}, {}, {}, {}, {}, {}, null, {})
        }
        awaitText("inspect step 9")
        rule.onNode(hasText("inspect step 9")).assertIsDisplayed()
        rule.onNode(hasText("检查各线路用量")).assertIsDisplayed()
        shoot("work-inline-active")
        rule.runOnIdle { state = state.afterTurnEnd("s1", false) }
        rule.onNode(hasText("inspect step 9")).assertDoesNotExist()
        rule.onNode(hasText("运行命令 等 9 项")).assertIsDisplayed()
        shoot("work-inline-finished")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-xhdpi")
    fun liveStepsOnANarrowScreenKeepTheFullActivityButton() {
        val command = "./gradlew testDebugUnitTest --tests SessionUiLogicTest"
        showConversation(workState(
            call("t1", "bash", """{"command":"git status"}"""),
            call("t2", "bash", """{"command":"$command"}""", done = false),
        ))
        rule.onNode(hasText(command)).assertIsDisplayed()
        rule.onNode(hasContentDescription("Open full activity: Run command · 2 calls")).assertIsDisplayed()
        shoot("work-inline-narrow-en")
        tap("Open full activity: Run command · 2 calls")
        awaitText("Turn activity")
    }

    @Test fun sessionWorkSurfaces() {
        val meta = json("""{"diffs":[{"path":"/project/app/session/SessionList.kt","oldText":"val count = 0\nshow(count)","newText":"val count = items.size\nshow(count)"}]}""")
        val edit = call("e1", "apply_patch", "{}").copy(card = ToolPresenters.card(ToolCallInput("apply_patch", "{}", "ok", false, true, meta)))
        val todos = """{"todos":[{"content":"核对会话列表和历史加载条件","status":"completed"},{"content":"更新文件预览和会话详情","status":"in_progress"},{"content":"运行回归测试","status":"pending"}]}"""
        showConversation(workState(
            call("r1", "read", """{"file_path":"/project/README.md"}"""), edit, call("p1", "todo_write", todos),
            TranscriptItem(TranscriptItem.Kind.ASSISTANT, "历史已经到顶，不再显示加载入口。", id = "answer"),
        ))
        fun assertCollapsed() {
            rule.onNode(hasText("1/3")).assertIsDisplayed()
            rule.onNode(hasText("更新文件预览和会话详情")).assertIsDisplayed()
            rule.onNode(hasText("任务进度")).assertDoesNotExist()
            rule.onNode(hasText("核对会话列表和历史加载条件")).assertDoesNotExist()
            rule.onNode(hasText("运行回归测试")).assertDoesNotExist()
        }
        awaitText("1/3"); assertCollapsed(); shoot("session-plan-collapsed")
        tapText("1/3")
        listOf("任务进度", "核对会话列表和历史加载条件", "更新文件预览和会话详情", "运行回归测试").forEach {
            rule.onNode(hasText(it)).assertIsDisplayed()
        }
        shoot("session-plan")
        tapText("1/3"); assertCollapsed()
        assertTrue(rule.onAllNodes(hasText("运行回归测试")).fetchSemanticsNodes().isEmpty())
        tap("会话文件：2"); awaitText("README.md"); shoot("session-files")
        tapText("查看改动"); awaitText("val count = items.size"); shoot("session-changes")
        tapText("SessionList.kt"); rule.waitForIdle()
        assertTrue(rule.onAllNodes(hasText("val count = 0")).fetchSemanticsNodes().isEmpty())
        tapText("会话文件"); awaitText("README.md")
        rule.onAllNodes(hasText("筛选文件")).onFirst().performTextReplacement("README")
        rule.waitForIdle()
        assertTrue(rule.onAllNodes(hasText("SessionList.kt")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun jobAndSubagentCardsInChinese() = renderJobAndSubagentCards(chinese = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h860dp-xhdpi")
    fun jobAndSubagentCardsInEnglish() = renderJobAndSubagentCards(chinese = false)

    private fun renderJobAndSubagentCards(chinese: Boolean) {
        val language = if (chinese) "zh" else "en"
        val command = "./gradlew testDebugUnitTest --tests dev.dsh.whale.ui.session.TranscriptTimelineTest " +
            "--tests dev.dsh.whale.ui.session.SubagentThreadTitleTest --tests dev.dsh.whale.ui.session.RosterGroupingTest --offline"
        val job = JobView("build", "command", command, JobStatus.Running, startedAt = (now - minute).toDouble())
        val reviewer = if (chinese) "检查会话历史" else "Review session history"
        val tester = if (chinese) "运行界面测试" else "Run UI tests"
        val writer = if (chinese) "整理发布说明" else "Prepare release notes"
        val state = conversation.copy(
            titles = mapOf("tester" to tester),
            sessions = listOf(
                session("reviewer", reviewer, 1, whale, parent = "s1").copy(origin = "subagent"),
                session("tester", "Old title", 1, whale, parent = "s1").copy(origin = "subagent"),
            ),
            threads = SubagentThreads().catalog("reviewer", label = "Original label", restored = true)
                .catalog("writer", label = writer, restored = true),
        )
        val output = "Agent host sent a message: " + if (chinese) "历史记录已恢复。空白页会继续加载，直到出现较早的消息。"
            else "History restored. Empty pages now advance until earlier messages appear."
        val messages = listOf(
            TranscriptItem(TranscriptItem.Kind.USER, output, task = TaskMessage(TaskMessage.Kind.RELAY, "reviewer")),
            TranscriptItem(TranscriptItem.Kind.TOOL_CALL, if (chinese) "请检查深浅色下的界面。" else "Check both themes.",
                task = TaskMessage(TaskMessage.Kind.SENT, "tester")),
            TranscriptItem(TranscriptItem.Kind.NOTICE, if (chinese) "发布说明已更新。" else "Release notes updated.",
                task = TaskMessage(TaskMessage.Kind.NOTICE, "writer")),
        )
        page(0, bar = false) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                JobSummaryRow(job, now)
                messages.forEach { item ->
                    TranscriptItemCard(item, sessionStore, state, "s1", ContextBlockMode.FOLDED,
                        onOpenSession = {}, onOpenQuestions = {}, onForkFromRow = {})
                }
            }
        }
        val summary = jobSummary(command)
        listOf(summary, reviewer, tester, writer).forEach { rule.onNode(hasText(it)).assertIsDisplayed() }
        rule.onNode(hasText(command)).assertDoesNotExist()
        messages.forEach { rule.onNode(hasText(it.text)).assertDoesNotExist() }
        shoot("session-cards-$language-collapsed")
        tapText(summary)
        tapText(reviewer)
        rule.onNode(hasText(command)).assertIsDisplayed()
        rule.onNode(hasText(output)).assertIsDisplayed()
        shoot("session-cards-$language-expanded")
        tapText(reviewer)
        tapText(summary)
        rule.onNode(hasText(output)).assertDoesNotExist()
        rule.onNode(hasText(command)).assertDoesNotExist()
    }

    private val modelPickerPreview = conversation.copy(
        turnRunning = false,
        modelSupport = ComposerSupport.Supported,
        effortSaveSupport = ComposerSupport.Supported,
        models = ModelCatalog(
            current = ModelSelection("deepseek", "deepseek-v4.1-flash", "max"),
            groups = listOf(
                ModelProviderGroup("deepseek", "DeepSeek Account", listOf(
                    ModelChoice(
                        "deepseek-v4.1-flash", "DeepSeek-V4.1-Flash",
                        description = "Flash model description that must stay out of the picker.",
                        reasoning = ModelReasoning(
                            listOf(ReasoningEffort("low", "low"), ReasoningEffort("high", "high"), ReasoningEffort("max", "max")),
                            defaultEffort = "high",
                        ),
                    ),
                    ModelChoice(
                        "deepseek-v4-pro", "DeepSeek-V4-Pro",
                        description = "Stronger agentic coding, knowledge, and difficult reasoning; suited to complex or quality-critical tasks at higher cost.",
                    ),
                )),
                ModelProviderGroup("qoder", "Qoder（订阅）", listOf(
                    ModelChoice("deepseek-flash", "DeepSeek-Flash", description = "Qoder model description that must stay out of the picker."),
                )),
            ),
        ),
    )

    @Test fun modelSheetUsesALadderSliderAndHidesModelDescriptions() {
        page(0, bar = false) { ModelSheet(sessionStore, modelPickerPreview, {}) }
        awaitText("DeepSeek-V4.1-Flash")
        rule.waitForIdle()
        val slider = rule.onNode(hasContentDescription("思考强度"))
        val info = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(ProgressBarRangeInfo(2f, 0f..2f, 1), info)
        assertTrue(rule.onAllNodes(hasText("Flash model description", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodes(hasText("Stronger agentic coding", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodes(hasText("Qoder model description", substring = true)).fetchSemanticsNodes().isEmpty())
        shoot("model-sheet")
    }

    @Test fun questionSheet() {
        val question = RemoteQuestion(
            "q", "发布前要跑哪些检查？", header = "检查范围",
            options = listOf(QuestionOption("只跑单测", "约 1 分钟"), QuestionOption("单测加 Lint", "约 4 分钟"), QuestionOption("完整回归", "需要连接真机")),
        )
        showConversation(conversation.copy(questions = listOf(QuestionRequest("s1", "c9", "open", listOf(question)))))
        awaitText("只跑单测"); shoot("question")
    }

    // ---------- Board ----------

    private fun json(raw: String): JsonObject = WireJson.parseToJsonElement(raw).jsonObject

    private val tasks = listOf(
        BoardTask(
            "t1", "升级安卓端的图标与配色", prompt = "## 目标\n\n把所有页面换成同一套图标，并统一状态色。\n\n1. 盘点现有图标\n2. 按含义建立映射\n3. 逐页替换\n\n**验收**：深色与浅色都要目检。\n\n" + (1..9).joinToString("\n") { "- 第 $it 项检查：页面在两种主题下层级清楚" },
            status = "running", updatedAt = now - 6 * minute, tags = listOf(BoardTag("android"), BoardTag("ui")), model = "deepseek/deepseek-chat", reasoningEffort = "high",
            executions = listOf(BoardExecution("e1", "s1", now - 6 * minute)),
        ),
        BoardTask("t2", "每周检查依赖更新", description = "列出可升级的依赖并说明风险。", status = "todo", updatedAt = now - 90 * minute, schedule = BoardSchedule(true, cron = "0 9 * * 1")),
        BoardTask(
            "t3", "生成发布说明", prompt = "汇总本周合并的改动。", status = "running", updatedAt = now - 40 * minute, parentId = "t1",
            executions = listOf(BoardExecution("e0", "s5", now - 60 * minute, now - 40 * minute, "succeeded")),
        ),
        BoardTask("t4", "跑一次完整回归", status = "failed", updatedAt = now - 300 * minute, executions = listOf(BoardExecution("e4", "s4", now - 310 * minute, now - 300 * minute, "failed", "Gradle 退出码 1"))),
    )

    private fun boardStore() = BoardStore(object : BoardTransport {
        override suspend fun boardSnapshot() = buildJsonObject {
            put("mode", "reset"); put("token", ""); put("revision", 3)
            put("snapshot", BoardSnapshot(3, tasks, power = BoardPower("idle", true, runningSessions = 2), sessionDefaultPermission = "workspace-write").toJson())
        }
        override suspend fun boardOptions() = json("""{"verification":{"catalog":{"groups":[{"id":"deepseek","name":"DeepSeek","models":[{"id":"deepseek-chat","name":"DeepSeek Chat","reasoning":{"efforts":[{"id":"low","name":"Low"},{"id":"high","name":"High"}],"defaultEffort":"high"}}]}]}},"meta":{"sessionDefaultPermission":"workspace-write","maxSubtaskDepth":1,"teamRunAvailable":true,"goalRunEnabled":true}}""")
        override suspend fun applyBoard(command: BoardCommand) = error("read only fixture")
    })

    @Test fun board() {
        val store = boardStore()
        page(1) { BoardRoute(store, {}) }
        awaitText("升级安卓端"); shoot("board")
        tap("看板选项"); awaitText("只看已归档"); shoot("board-options")
    }

    @Test fun newTask() {
        val store = boardStore()
        page(1) { BoardRoute(store, {}) }
        awaitText("升级安卓端"); tapText("新建任务"); awaitText("创建任务"); shoot("new-task")
    }

    @Test fun taskDetailReadsFirstThenEdits() {
        val store = boardStore()
        page(1, bar = false) { BoardRoute(store, {}) }
        awaitText("升级安卓端"); tapText("升级安卓端的图标与配色")
        awaitText("运行设置"); shoot("task")
        tap("编辑任务"); awaitText("保存更改"); shoot("task-edit")
    }

    // ---------- Agents ----------

    private val squads = """[{"id":"q1","name":"发布小队","description":"负责打包、回归与发布说明","leadPreset":"liangshen","order":1,"members":[{"id":"m1","name":"主控","preset":"liangshen","permission":"workspace-write"},{"id":"m2","name":"评审","model":"deepseek/deepseek-chat","reasoningEffort":"high","brief":"合并前读完差异"}]},{"id":"q2","name":"文档小队","order":2,"members":[{"id":"m3","name":"编辑"}]}]"""
    private val runs = """[{"id":"run-1","squadId":"q1","kind":"member","memberId":"m2","sessionId":"session-7f3a91","createdAt":${now - 3 * minute},"status":"running"},{"id":"run-2","squadId":"q1","kind":"squad","sessionId":"session-20bc44","createdAt":${now - 200 * minute},"status":"settled"},{"id":"run-3","squadId":"q2","kind":"member","memberId":"m3","createdAt":${now - 900 * minute},"status":"failed","failure":"宿主拒绝启动：预设已损坏"}]"""

    private fun showAgents() {
        val store = SquadsStore(object : SquadsTransport {
            override suspend fun squadsState() = json("""{"squads":$squads,"runs":$runs}""")
            override suspend fun squadsList() = json("""{"squads":$squads}""")
            override suspend fun squadsRuns() = json("""{"runs":$runs}""")
            override suspend fun squadsRunMember(squadId: String, memberId: String, firstMessage: String?) = error("read only fixture")
            override suspend fun squadsRunSquad(squadId: String, goal: String?) = error("read only fixture")
        }, { setOf(ProtocolV1.Capability.SQUADS) })
        val agents = AgentDirectoryStore(object : AgentDirectoryTransport {
            override suspend fun listPresets() = json("""{"presets":[{"id":"liangshen","name":"良审","description":"擅长读差异与找回归","isDefault":true},{"id":"writer","name":"写手","description":"整理说明与变更记录"},{"id":"old","name":"旧预设","broken":"缺少定义文件"}]}""")
            override suspend fun createSession(request: JsonObject) = error("read only fixture")
        }, { setOf(ProtocolV1.Capability.AGENTS) })
        page(2) { SquadsRoute(store, agents, {}) }
        awaitText("发布小队")
    }

    @Test fun agentPages() {
        showAgents(); shoot("agents")
        tapText("运行"); awaitText("宿主拒绝启动"); shoot("agent-runs")
        tapText("预设"); awaitText("写手"); shoot("agent-presets")
    }

    @Test fun squadDetail() { showAgents(); tapText("发布小队"); awaitText("主控"); shoot("squad") }

    // ---------- Settings ----------

    @Test fun opsFilesBackFromRootExitsPickerWithoutReopeningDirectory() {
        val transport = FakeOpsTransport()
        transport.handler = { method, _ -> when (method) {
            OpsMethod.SESSION_LIST -> json("""{"sessions":[{"id":"a","title":"手机端","cwd":"/repo"}]}""")
            OpsMethod.FILES_LIST -> json("""{"path":".","entries":[{"name":"docs","type":"directory"}]}""")
            else -> json("{}")
        } }
        val store = FileOpsStore(transport)
        var exited = false
        page(4, bar = false) { FileOpsScreen(store, onBack = { exited = true }) }
        awaitText("repo"); tapText("repo"); awaitText("docs")
        tap("返回"); awaitText("搜索工作区或会话"); tap("返回")
        rule.runOnIdle { assertTrue(exited) }
    }

    @Test fun opsJobsCanStartUnassignedThenSelectSessionWithoutStaleResults() {
        val transport = FakeOpsTransport()
        transport.handler = { method, payload -> when (method) {
            OpsMethod.SESSION_LIST -> json("""{"sessions":[{"id":"a","title":"功能规划","cwd":"/whale"}]}""")
            OpsMethod.JOBS_LIST -> if (payload["sessionId"] == null) {
                json("""{"scope":"unowned","jobs":[{"id":"other","label":"检查服务","status":"completed"}]}""")
            } else json("""{"scope":"session","sessionId":"a","jobs":[{"id":"build","label":"构建应用","kind":"command","status":"running"}]}""")
            else -> json("{}")
        } }
        val store = JobOpsStore(transport)
        try {
            page(4, bar = false) { JobOpsScreen(store, onBack = {}) }
            awaitText("whale"); assertEquals(0, transport.callCount(OpsMethod.JOBS_LIST))
            tapText("未关联会话"); awaitText("检查服务")
            tapText("会话任务"); awaitText("whale"); tapText("whale"); awaitText("构建应用")
            assertTrue(rule.onAllNodes(hasText("检查服务")).fetchSemanticsNodes().isEmpty())
            shoot("ops-jobs")
        } finally { store.close() }
    }


    @Test fun opsFileReaderSwitchesBetweenMarkdownAndSource() {
        val transport = FakeOpsTransport()
        val markdown = listOf(
            "# Whale 仓库指南", "", "**Whale** 是移动端遥控客户端。支持查看工作区文件，管理会话与后台任务。", "",
            "## 开发环境", "", "- Android · Kotlin + Jetpack Compose", "- iOS · SwiftUI", "",
            "| 模块 | 说明 |", "| --- | --- |", "| `app` | 手机端界面 |", "| `core` | 协议与连接 |", "",
            "> 工作区文件为只读预览。", "", "```sh", "./gradlew testDebugUnitTest", "```",
        ).joinToString("\n")
        transport.handler = { method, _ -> when (method) {
            OpsMethod.FILES_LIST -> json("""{"path":".","entries":[{"name":"docs","type":"directory"},{"name":"README.MD","type":"file","size":1680}]}""")
            OpsMethod.FILES_READ -> {
                kotlinx.coroutines.delay(50)
                buildJsonObject {
                    put("absolutePath", "/project/README.MD"); put("version", "v1"); put("offset", 1)
                    put("text", markdown); put("lines", markdown.lines().size); put("eof", true)
                }
            }
            else -> json("{}")
        } }
        val store = FileOpsStore(transport)
        page(0, bar = false) { FileOpsSheet(store, "s1", "/project") {} }
        awaitText("README.MD"); shoot("ops-files")
        tapText("README.MD"); awaitText("Whale 仓库指南")
        assertTrue(rule.onAllNodes(hasText("# Whale", substring = true)).fetchSemanticsNodes().isEmpty())
        shoot("ops-markdown")
        tapText("源码"); awaitText("# Whale")
        tapText("预览"); awaitText("Whale 仓库指南")
        tap("返回"); awaitText("docs")
        assertEquals(1, transport.callCount(OpsMethod.FILES_READ))
    }

    @Test fun workspaceScopePathUsesOneEllipsizedLine() {
        val path = "C:\\Users\\A\\Documents\\ChatGPT\\dsh-claude-style\\packages\\remote-bridge\\src"
        page(0, bar = false) { ScopeHeader("dsh-claude-style", path, {}) }
        val layouts = mutableListOf<TextLayoutResult>()
        rule.runOnIdle {
            rule.onAllNodes(hasText(path), useUnmergedTree = true).onFirst().fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))
    }

    @Test fun emptyStateCentersContentAcrossAvailableWidth() {
        page(0, bar = false) { Column { EmptyState("暂无任务", "说明") } }
        val bounds = rule.onAllNodes(hasText("暂无任务")).onFirst().fetchSemanticsNode().boundsInRoot
        assertEquals(rule.activity.window.decorView.width / 2f, bounds.center.x, 1f)
    }

    @Test fun opsChooseWorkspaceAndSession() {
        val transport = FakeOpsTransport()
        transport.handler = { method, _ -> when (method) {
            OpsMethod.SESSION_LIST -> json("""{"sessions":[
                {"id":"a","title":"优化手机端操作","cwd":"C:\\work\\whale"},
                {"id":"b","title":"整理测试方案","cwd":"C:\\work\\whale"},
                {"id":"c","origin":"subagent","parentSessionId":"a","title":"后台运行","cwd":"C:\\work\\whale"},
                {"id":"d","title":"修复按钮","cwd":"/work/console"}]}""")
            else -> JsonArray(emptyList())
        } }
        page(4, bar = false) { TerminalOpsScreen(transport) {} }
        awaitText("whale"); tapText("whale"); awaitText("整理测试方案")
        assertTrue(rule.onAllNodes(hasText("后台运行")).fetchSemanticsNodes().isEmpty())
        shoot("ops-workspaces")
        tapText("整理测试方案"); awaitText("新建终端")
        assertEquals("b", transport.callsFor(OpsMethod.TERMINAL_LIST).single()["sessionId"].toString().trim('"'))
    }

    @Test fun opsDiagnosticsShowReadableLabelsAndExpandableDetails() {
        val transport = FakeOpsTransport()
        transport.handler = { method, _ -> when (method) {
            OpsMethod.HOST_READINESS -> json("""{"ready":true,"domains":{"session":{"available":true},"files":{"available":true},
                "fileReferences":{"available":true},"jobs":{"available":true,"kill":true},"plugins":{"available":false},"terminal":{"available":true}}}""")
            OpsMethod.DIAGNOSTICS_LINK -> json("""{"hostTag":"Desktop","paired":true,"gateway":{"ok":true,"latencyMs":9},"endpoints":{"jobsFollow":true}}""")
            else -> json("{}")
        } }
        val store = DiagnosticsOpsStore(transport)
        page(4, bar = false) { DiagnosticsOpsScreen(store, onBack = {}) }
        awaitText("文件引用"); shoot("ops-diagnostics")
        assertTrue(rule.onAllNodes(hasText("jobsFollow")).fetchSemanticsNodes().isEmpty())
        tapText("技术详情"); awaitText("jobsFollow")
    }

    @Test fun opsNotificationPreferences() {
        var prefs by mutableStateOf(HostPushPreferences(quietHours = PushQuietHours(enabled = true), mutedSessionIds = setOf("a")))
        page(4, bar = false) {
            OpsPageFrame("通知设置", onBack = {}) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    NotificationOptions(prefs, mapOf("a" to "整理测试方案")) { prefs = it }
                }
            }
        }
        awaitText("次日 07:00"); shoot("ops-notifications")
        tapText("取消静音"); rule.runOnIdle { assertTrue(prefs.mutedSessionIds.isEmpty()) }
        tapText("开始"); awaitText("确认"); tapText("取消")
        rule.runOnIdle { assertEquals(1320, prefs.quietHours.startMinute) }
    }

    @Test fun opsRosterOnlyRunsCanOpenInParentSheet() {
        val state = roster.copy(selectedSessionId = "s1", sessions = roster.sessions.map {
            if (it.id == "s3") it.copy(origin = "subagent", agentRunning = true) else it
        })
        var opened = ""
        page(0, bar = false) {
            SessionRosterPane(sessionStore, state, SessionRosterFilter(), {}, null, {}, {}, {}, {}, { _, _ -> }, {})
            ThreadsSheet(state.subagentRuns("s1"), { opened = it }, {})
        }
        awaitText("核对依赖许可证")
        assertEquals(1, rule.onAllNodes(hasText("核对依赖许可证")).fetchSemanticsNodes().size)
        shoot("ops-subagents"); tapText("核对依赖许可证")
        rule.runOnIdle { assertEquals("s3", opened) }
    }


    @Test fun showsConfirmedPunchedAndRegionalLanes() {
        val state = mutableStateOf(ActiveRoute("peer", "wss://relay.test", 3, "relay", carrier = "udp",
            connectionGeneration = 1L, writerGeneration = 2L, encrypted = true, roundTripMs = 27L))
        page(4, bar = false) {
            ListGroup(title = "链路信息") { RouteDetails(state.value, RouteMode.AUTO) {} }
        }
        awaitText("UDP 直连")
        shoot("connection-bond")
        rule.runOnIdle { state.value = state.value.copy(carrier = "tcp") }
        awaitText("TCP 直连")
        rule.runOnIdle { state.value = state.value.copy(carrier = "quic") }
        awaitText("QUIC 直连")
        shoot("connection-quic")
        rule.runOnIdle { state.value = state.value.copy(carrier = "region") }
        awaitText("区域中继")
    }

    @Test fun connectionRouteShowsEncryptionAndChangesMode() {
        val mode = mutableStateOf(RouteMode.AUTO)
        val route = ActiveRoute("local", "ws://192.168.1.7:8099", 0, "lan", connectionGeneration = 1L, writerGeneration = 1L,
            encrypted = true, handshakeMs = 68L, roundTripMs = 12L, directCandidates = 2)
        page(4, bar = false) {
            ListGroup(title = "链路信息") { RouteDetails(route, mode.value) { mode.value = it } }
        }
        awaitText("会话已加密")
        awaitText("12 毫秒")
        tapText("本次连接策略")
        awaitText("仅直连")
        tapText("仅直连")
        rule.runOnIdle { assertEquals(RouteMode.DIRECT_ONLY, mode.value) }
        shoot("connection-route")
    }

    @Test fun settings() {
        val host = PairedHost("h1", "书房电脑", "ws://192.168.1.20:8099", deviceId = "d1", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        page(4) {
            SettingsHome(
                SettingsHomeState(
                    signedIn = true, name = "林一", email = "lin@example.com", linkLabel = "在线", linkColor = WhaleTheme.colors.success,
                    hosts = listOf(host, host.copy(id = "h2", alias = "公司工作站", origin = "wss://relay.example.com/h2")), activeHostId = "h1", version = "0.1.0-debug",
                ),
                {}, {}, {},
            )
        }
        shoot("settings")
    }

    @Test fun frameLogSupportsCopyAndClear() {
        val log = EventLog()
        log.write("LINK", "dial wss://relay.example.com")
        log.write("WARN", "connection failed: timeout after 30s")
        page(4, bar = false) { FrameLogDialog(log, onDismiss = {}) }
        awaitText("帧日志")
        awaitText("connection failed")
        shoot("frame-log")
        tapText("复制")
        awaitText("已复制")
        shoot("frame-log-copied")
        tapText("清空")
        awaitText("暂无诊断日志")
        shoot("frame-log-empty")
    }

    private fun previewUpdateController(): UpdateController {
        val prefs = object : UpdatePreferences {
            private val m = HashMap<String, Any>()
            override fun getBoolean(key: String, default: Boolean) = m[key] as? Boolean ?: default
            override fun putBoolean(key: String, value: Boolean) { m[key] = value }
            override fun getLong(key: String, default: Long) = m[key] as? Long ?: default
            override fun putLong(key: String, value: Long) { m[key] = value }
            override fun getString(key: String) = m[key] as? String
            override fun putString(key: String, value: String) { m[key] = value }
        }
        val installer = object : ApkInstalling {
            override suspend fun downloadAndVerify(asset: ReleaseAsset, currentVersionCode: Long, onProgress: (Long, Long?) -> Unit) = File("unused.apk")
            override fun canInstallPackages() = true
            override fun openInstallPermissionSettings() = true
            override fun launchInstaller(apk: File) = true
        }
        return UpdateController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            source = UpdateReleaseSource { dev.dsh.whale.update.UpdateCheckOutcome.Unavailable("not called") },
            installer = installer,
            currentVersionName = "0.1.0",
            currentVersionCode = 5L,
            prefs = prefs,
        )
    }

    private fun previewRelease(tag: String, version: String, build: Long, notes: String) = AppRelease(
        tag = tag,
        version = AppReleaseVersion.parse(version, build)!!,
        title = "Whale Android $version",
        notesMarkdown = notes,
        htmlUrl = "https://github.com/zhu1090093659/whale/releases/tag/$tag",
        publishedAt = "2026-12-25T12:00:00Z",
        apk = ReleaseAsset("whale-android-$version.apk", "https://github.com/zhu1090093659/whale/releases/download/$tag/whale.apk", 26_400_000L, "a".repeat(64)),
    )

    @Test fun updateSheetAggregatesMultipleVersions() {
        val controller = previewUpdateController()
        val r3 = previewRelease("android-v0.1.2-build.20", "0.1.2", 20L, """## What's Changed
* 新增应用内自动更新与跨版本更新说明聚合
* 新建会话页支持顶部选择工作区与预设模式
* 工作区会话全部归档后仍可创建新会话

---
Automated build of abc123 for Android 12 or newer.
Signing certificate SHA-256: `AAAA`""")
        val r2 = previewRelease("android-v0.1.1-build.18", "0.1.1", 18L, "## What's Changed\n* 修复长会话历史分页偶发闪烁\n* 优化弱网下的重连退避策略")
        val r1 = previewRelease("android-v0.1.0-build.15", "0.1.0", 15L, "## What's Changed\n* 修复小组件在深色模式下的对比度问题")
        val state = UpdateUiState(
            currentVersionName = "0.1.0",
            currentVersionCode = 5L,
            offer = UpdateOffer(listOf(r3, r2, r1)),
            latestRelease = r3,
            dialogVisible = true,
        )
        page(4, bar = false) { UpdateSheet(controller, state, {}) }
        awaitText("发现新版本 0.1.2"); shoot("update-aggregated")
        controller.close()
    }

    @Test fun updateSheetUpToDateStillShowsReleaseNotes() {
        val controller = previewUpdateController()
        val latest = previewRelease("android-v0.1.2-build.20", "0.1.2", 20L, "## What's Changed\n* 新增自动更新\n* 优化会话创建体验")
        val state = UpdateUiState(
            currentVersionName = "0.1.2",
            currentVersionCode = 20L,
            checkStatus = UpdateCheckStatus.UP_TO_DATE,
            latestRelease = latest,
            dialogVisible = true,
        )
        page(4, bar = false) { UpdateSheet(controller, state, {}) }
        awaitText("已是最新版本"); shoot("update-up-to-date")
        controller.close()
    }

    @Test fun settingsWithAvailableUpdate() {
        page(4) {
            SettingsHome(
                SettingsHomeState(
                    linkLabel = "在线", linkColor = WhaleTheme.colors.success, version = "0.1.0",
                    autoCheckUpdates = true, updateAvailableVersion = "0.1.2",
                ),
                {}, {}, {},
            )
        }
        shoot("settings-update")
    }

    @Test fun addSelfHostedWhenOfficialSlotsAreFull() {
        val hosts = (1..2).map { PairedHost("h$it", "Host $it", "wss://h$it.dsh-market.com",
            deviceId = "d$it", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1) }
        val fake = PairingAttemptTest.FakePairingHost()
        val hooks = object : PairingAttemptHooks by fake.hooks {
            override suspend fun preparePairing(parsed: BootstrapToken) {
                HostQuota.check(hosts, null, parsed.origin, parsed.relayOrigin)
            }
        }
        var added = false
        page(4, bar = false) {
            PairingCard(hooks, hosts, onFailure = {}, onSuccess = { added = true })
        }
        awaitText("官方中继已用 2/2")
        tapText("改为手动输入令牌")
        awaitText("自建中继地址")
        shoot("host-add")
        val fields = rule.onAllNodes(hasSetTextAction())
        fun submit() { rule.onNode(hasText("配对这台手机") and hasClickAction()).performClick() }
        fields[0].performTextReplacement("wss://third.dsh-market.com/ios/v1?token=ticket")
        submit(); awaitText("官方中继最多支持 2 台宿主")
        assertEquals(0, fake.pairCalls)
        fields[0].performTextReplacement("ticket")
        fields[1].performTextReplacement("wss://studio.example")
        submit()
        rule.waitUntil(5_000) { added }
        assertEquals("wss://studio.example", fake.relayOrigin)
        assertEquals(1, fake.pairCalls)
    }

    @Test fun pairing() {
        // Pairing reads the Android key store at start-up; nothing is stored in it here, so any key store will do.
        val keyStore = object : Provider("AndroidKeyStore", 1.0, "test") {
            init { put("KeyStore.AndroidKeyStore", "org.bouncycastle.jcajce.provider.keystore.bc.BcKeyStoreSpi\$Std") }
        }
        Security.addProvider(keyStore)
        val core = try { CoreContainer(rule.activity) } finally { Security.removeProvider(keyStore.name) }
        // Rebinding the main socket must preserve the explicit relay type even with no official suffix.
        val saved = core.snapshotRoutes()
        core.updatePairingRoutes(emptyList(), "wss://studio.example")
        core.setExplicitRoute("wss://studio.example")
        assertEquals("wss://studio.example", core.relayOrigin)
        assertTrue(core.directOrigins.isEmpty())
        core.restoreRoutes(saved)
        page(4, bar = false) { ConnectionScreen(core, {}) }
        awaitText("扫描二维码"); shoot("pairing")
    }

    @Test fun accountPagesSignedOut() {
        val account = AccountStore(null, object : AccountVault {
            override fun load(): AccountSession? = null
            override fun save(session: AccountSession) = Unit
            override fun clear() = Unit
        })
        val addresses = ServiceAddressStore(object : ServiceAddressVault {
            override fun load(): ServiceAddresses? = null
            override fun save(addresses: ServiceAddresses) = Unit
        })
        var shown by mutableStateOf(SettingsPage.ACCOUNT)
        page(4, bar = false) {
            AccountSettingsRoute(account, addresses, null, { null }, {}, shown, {}, {})
        }
        shoot("account")
        rule.runOnIdle { shown = SettingsPage.SERVERS }; shoot("servers")
        rule.runOnIdle { shown = SettingsPage.VAULT }; shoot("vault")
    }

    @Test fun teamConnect() {
        val account = TeamHubAccount(baseUrl = "https://hub.example.com", vault = object : TeamHubCredentialVault {
            override fun load(): TeamHubTokens? = null
            override fun save(tokens: TeamHubTokens) = Unit
            override fun clear() = Unit
        }, scope = CoroutineScope(SupervisorJob()))
        val store = TeamHubStore(account)
        page(3) { TeamRoute(store, {}, teamHubAccount = account, onOpenOAuth = {}, onOpenAccountSettings = {}) }
        awaitText("连接你的团队"); shoot("team")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "dark={0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf(true), arrayOf(false))
    }
}
