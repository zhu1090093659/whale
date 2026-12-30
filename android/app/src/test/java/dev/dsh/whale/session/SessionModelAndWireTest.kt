package dev.dsh.whale.session

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.AgentPresetRoster
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.AttachmentLimits
import dev.dsh.whale.session.model.AttachmentRejection
import dev.dsh.whale.session.model.AttachmentRejectionReason
import dev.dsh.whale.session.model.BinaryData
import dev.dsh.whale.session.model.CachedPrefix
import dev.dsh.whale.session.model.DiffHunk
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.HistoryMethod
import dev.dsh.whale.session.model.HistoryPager
import dev.dsh.whale.session.model.ImageRef
import dev.dsh.whale.session.model.InjectedContext
import dev.dsh.whale.session.model.JobNotice
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.JobsBox
import dev.dsh.whale.session.model.JobsState
import dev.dsh.whale.session.model.JobsReducer
import dev.dsh.whale.session.model.KeyValue
import dev.dsh.whale.session.model.LinkItem
import dev.dsh.whale.session.model.MatchGroup
import dev.dsh.whale.session.model.MatchLine
import dev.dsh.whale.session.model.MessageActor
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.MessageSegment
import dev.dsh.whale.session.model.ModelCatalog
import dev.dsh.whale.session.model.NumberedLine
import dev.dsh.whale.session.model.OffloadedImages
import dev.dsh.whale.session.model.PermissionCurrent
import dev.dsh.whale.session.model.PermissionPreset
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.Questions
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.session.model.RosterGrouping
import dev.dsh.whale.session.model.RosterQuery
import dev.dsh.whale.session.model.RowMerge
import dev.dsh.whale.session.model.SessionAttachment
import dev.dsh.whale.session.model.SessionDelta
import dev.dsh.whale.session.model.SessionHistory
import dev.dsh.whale.session.model.SessionPermissions
import dev.dsh.whale.session.model.SnapshotCursor
import dev.dsh.whale.session.model.SnapshotMerge
import dev.dsh.whale.session.model.SnapshotRenderer
import dev.dsh.whale.session.model.StreamingJSON
import dev.dsh.whale.session.model.SubagentThreads
import dev.dsh.whale.session.model.TokenUsage
import dev.dsh.whale.session.model.ToolBlock
import dev.dsh.whale.session.model.ToolCallInput
import dev.dsh.whale.session.model.ToolCallLine
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolCardCodec
import dev.dsh.whale.session.model.ToolImageBook
import dev.dsh.whale.session.model.ToolImageOutcome
import dev.dsh.whale.session.model.ToolImagePresentation
import dev.dsh.whale.session.model.ToolImageState
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.ToolPresenters
import dev.dsh.whale.session.model.TopicThread
import dev.dsh.whale.session.model.TopicThreadAnchors
import dev.dsh.whale.session.model.TopicThreadLedger
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.TranscriptStream
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.UISurfaces
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.UsageCard
import dev.dsh.whale.session.model.UsageContext
import dev.dsh.whale.session.model.UsageStats
import dev.dsh.whale.session.model.UsageStatsAnswer
import dev.dsh.whale.session.model.UsageTotals
import dev.dsh.whale.session.model.UserMessageLedger
import dev.dsh.whale.session.model.WireRows
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.wire.SessionWireApi
import java.util.Base64
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun assertLinkError(match: (DeepLinkError) -> Boolean, raw: String) {
    val err = runCatching { DeepLinkParser.parse(raw) }.exceptionOrNull()
    assertTrue("expected DeepLinkError for " + raw + ", got " + err, err is DeepLinkError && match(err))
}

private fun TestScope.wireCall(block: suspend () -> Any): () -> Deferred<Any> =
    { async { block() } }

class SessionModelAndWireTest {
    @Test fun deepLinkParserCoversAllSixRoutesAndStrictValidation() {
        assertEquals(DeepLink.Root, DeepLinkParser.parse("whale://"))
        assertEquals(DeepLink.Root, DeepLinkParser.parse("whale:///"))
        assertEquals(DeepLink.Root, DeepLinkParser.parse("WHALE://ROOT"))
        assertEquals(DeepLink.Session("session-abc"), DeepLinkParser.parse("whale://session/session-abc"))
        assertEquals(DeepLink.New("ws-1", "liangshen"), DeepLinkParser.parse("whale://new?workspace=ws-1&preset=liangshen"))
        assertEquals(DeepLink.New(null, null), DeepLinkParser.parse("whale://new?workspace="))
        assertEquals(DeepLink.Answer("s1", "s1/c1"), DeepLinkParser.parse("whale://answer?session=s1&key=s1%2Fc1"))
        assertEquals(DeepLink.Answer("s1", "s1/c1"), DeepLinkParser.parse("whale://answer?session=s1&key=s1/c1#frag"))
        assertEquals(DeepLink.Send("draft-uuid-1"), DeepLinkParser.parse("whale://send?draft=draft-uuid-1"))
        assertEquals(DeepLink.Running("s9"), DeepLinkParser.parse("whale://running?focus=s9"))
        assertEquals(DeepLink.Running(null), DeepLinkParser.parse("whale://running"))
        assertEquals("a+b", (DeepLinkParser.parse("whale://answer?session=a+b&key=a+b%2Fc") as DeepLink.Answer).sessionId)

        assertLinkError({ it is DeepLinkError.NotWhale }, "https://session/abc")
        assertLinkError({ it is DeepLinkError.MalformedUrl }, "not a url")
        assertLinkError({ it is DeepLinkError.MalformedUrl }, "whale://session/bad%2")
        assertLinkError({ it is DeepLinkError.MalformedUrl }, "whale://session/bad%ZZ")
        assertLinkError({ it is DeepLinkError.UnknownRoute }, "whale://board/1")
        assertLinkError({ it is DeepLinkError.UnknownRoute }, "whale:///session/abc")
        assertLinkError({ it is DeepLinkError.MissingParameter }, "whale://session")
        assertLinkError({ it is DeepLinkError.MissingParameter }, "whale://session/")
        assertLinkError({ it is DeepLinkError.UnsupportedForm }, "whale://session/a/b")
        assertLinkError({ it is DeepLinkError.UnsupportedForm }, "whale://session/a%2Fb")
        assertLinkError({ it is DeepLinkError.InvalidParameter }, "whale://session/a%20b")
        assertLinkError({ it is DeepLinkError.InvalidParameter }, "whale://session/" + "x".repeat(201))
        assertLinkError({ it is DeepLinkError.MissingParameter }, "whale://answer?session=s1")
        assertLinkError({ it is DeepLinkError.MismatchedKey }, "whale://answer?session=s1&key=s2%2Fc1")
        assertLinkError({ it is DeepLinkError.MismatchedKey }, "whale://answer?session=s1&key=noSlash")
        assertLinkError({ it is DeepLinkError.InvalidParameter }, "whale://send?draft=a%2Fb")
        assertLinkError({ it is DeepLinkError.DuplicateParameter }, "whale://new?workspace=a&WORKSPACE=b")
        assertNull(DeepLink.parseOrNull("https://evil"))
    }

    @Test fun toolPresentersRenderFamiliesAndInnerCallScannerAndRoundTrip() {
        val shell = ToolPresenters.card(
            ToolCallInput("bash", buildJsonObject { put("command", "ls -la") }.toString(), result = "file1\nexit code: 0", hasResult = true),
        )
        assertEquals(ToolCard.Status.OK, shell.status)
        assertEquals(ToolKind.COMMAND, shell.kind)
        assertTrue(shell.notes.contains("exit 0"))

        val codeSource = "// tools.fake({ description: 'no' })\nawait tools.bash({ command: 'ls -la' }); tools.read({ file_path: '/tmp/a.kt' });"
        val codeCard = ToolPresenters.card(
            ToolCallInput("run_code", buildJsonObject { put("code", codeSource) }.toString()),
        )
        val calls = codeCard.blocks.filterIsInstance<ToolBlock.Calls>().single().calls
        assertEquals(2, calls.size)
        assertEquals("ls -la", calls[0].detail)
        assertEquals("/tmp/a.kt", calls[1].detail)
        assertTrue(codeCard.blocks.none { it is ToolBlock.Code })
        assertEquals("Run command · Read", codeCard.summary)
        val codeRunCard = ToolPresenters.card(
            ToolCallInput("code_run", buildJsonObject { put("code", codeSource) }.toString(), result = "finished", hasResult = true),
        )
        assertEquals(ToolKind.CODE, codeRunCard.kind)
        assertEquals(2, codeRunCard.blocks.filterIsInstance<ToolBlock.Calls>().single().calls.size)
        assertTrue(codeRunCard.blocks.none { it is ToolBlock.Code })
        assertEquals("finished", (codeRunCard.blocks.filterIsInstance<ToolBlock.Text>().single()).text)

        val readMeta = buildJsonObject {
            put("path", "/a/b.kt"); put("totalLines", 99)
            put("lines", JsonArray(listOf(
                buildJsonObject { put("number", 1); put("text", "line1") },
                buildJsonObject { put("number", 2); put("text", "line2") },
            )))
        }
        val readCard = ToolPresenters.card(
            ToolCallInput("read", buildJsonObject { put("file_path", "/a/b.kt") }.toString(), result = "ignored", hasResult = true, meta = readMeta),
        )
        assertEquals(listOf("2 lines", "of 99"), readCard.notes)
        assertTrue(readCard.blocks.single() is ToolBlock.Code)

        val editMeta = buildJsonObject {
            put("diffs", JsonArray(listOf(buildJsonObject { put("path", "/a/b.kt"); put("oldText", "a"); put("newText", "b") })))
        }
        val editCard = ToolPresenters.card(
            ToolCallInput("edit", buildJsonObject { put("file_path", "/a/b.kt") }.toString(), hasResult = true, meta = editMeta),
        )
        assertTrue(editCard.blocks.single() is ToolBlock.Diff)

        val askArgs = buildJsonObject {
            put("questions", JsonArray(listOf(buildJsonObject {
                put("id", "q1"); put("question", "Pick"); put("header", "H")
                put("options", JsonArray(listOf(buildJsonObject { put("label", "A") }, buildJsonObject { put("label", "B") })))
            })))
        }.toString()
        val askResult = buildJsonObject {
            put("answers", JsonArray(listOf(buildJsonObject { put("id", "q1"); put("selected", JsonArray(listOf(JsonPrimitive("A")))) })))
        }.toString()
        val ask = ToolPresenters.card(ToolCallInput("ask_user_question", askArgs, result = askResult, hasResult = true))
        assertEquals("1 question", ask.summary)
        assertEquals("[x] A", (ask.blocks[1] as ToolBlock.Items).items[0])

        val img = ToolPresenters.card(
            ToolCallInput("codex_image_generate", buildJsonObject { put("prompt", "draw") }.toString(), result = "Saved /tmp/gen.png", hasResult = true),
        )
        assertTrue(img.blocks.first() is ToolBlock.Image)

        assertEquals(ToolCard.Status.RUNNING, ToolPresenters.card(ToolCallInput("mystery", buildJsonObject { put("path", "/x") }.toString())).status)
        assertEquals(ToolCard.Status.FAILED, ToolPresenters.card(ToolCallInput("bash", "{}", isError = true, hasResult = true)).status)
        assertTrue(ToolPresenters.covered.size >= 20)

        val complex = ToolCard(
            "t", "summary", listOf("n1"),
            listOf(
                ToolBlock.Text("plain"),
                ToolBlock.Code("kotlin", "val x = 1", listOf(NumberedLine(1, "val x = 1"))),
                ToolBlock.Diff(listOf(DiffHunk("p", "o", "n"))),
                ToolBlock.Items("t", listOf("a")),
                ToolBlock.Links(listOf(LinkItem("https://x", "t", "s"))),
                ToolBlock.Matches(listOf(MatchGroup("p", listOf(MatchLine(3, "m"))))),
                ToolBlock.KeyValues(listOf(KeyValue("k", "v"))),
                ToolBlock.Image(ImageRef("/i.png", "image/png", 10, 2, 3)),
                ToolBlock.Calls(listOf(ToolCallLine(ToolKind.READ, "/f"))),
            ),
            ToolCard.Status.OK,
        )
        assertEquals(complex, ToolCardCodec.fromJson(ToolCardCodec.toJson(complex)))
        val row = TranscriptItem(kind = TranscriptItem.Kind.USER, text = "你好", callId = "", seq = 12L, attachments = listOf(MessageAttachment("a1", "image/png", "n")))
        assertEquals(row, TranscriptItem.fromJson(row.toJson()))
    }

    @Test fun offloadedImagesJobNoticeAndInjectedContext() {
        val body = "before <path>/tmp/a.png</path><type>image</type><content>image/png, 100x50 px, 1234 bytes</content> after"
        val segs = OffloadedImages.segments(body)
        assertEquals(3, segs.size)
        assertEquals("before", (segs[0] as MessageSegment.Text).value)
        val img = (segs[1] as MessageSegment.Image).image
        assertEquals("/tmp/a.png", img.path)
        assertEquals(100, img.width)
        assertEquals(50, img.height)
        assertEquals(1234L, img.byteCount)
        assertEquals("after", (segs[2] as MessageSegment.Text).value)
        assertEquals(listOf(MessageSegment.Text("plain")), OffloadedImages.segments("plain"))
        assertTrue(OffloadedImages.hasImages(body))
        assertFalse(OffloadedImages.hasImages("plain path <path>/tmp/a.png</path>"))
        assertEquals(
            listOf(MessageAttachment("extra", "image/png", "other.png")),
            OffloadedImages.attachmentsOutsideInline(body, listOf(MessageAttachment("a1", "image/png", "a.png"), MessageAttachment("extra", "image/png", "other.png"))),
        )

        val injected = buildJsonObject {
            put("type", "user/message"); put("seq", 1)
            put("data", buildJsonObject {
                put("role", "user")
                put("source", buildJsonObject { put("kind", "dsh-chatgpt-subscription") })
                put("content", JsonArray(listOf(
                    buildJsonObject { put("type", "text"); put("text", "<path>C:\\Users\\A\\shot.png</path>\n<type>image</type>\n<content>image/png image, 390x1500 px, 34471 bytes</content>") },
                    buildJsonObject { put("type", "image"); put("attachment", buildJsonObject { put("attachmentId", "sha256:abc"); put("mediaType", "image/png"); put("name", "shot.png") }) },
                )))
            })
        }
        val renderedInjected = SnapshotRenderer.render(buildJsonObject {
            put("lastSeq", 1)
            put("turns", JsonArray(listOf(buildJsonObject { put("entries", JsonArray(listOf(injected))) })))
        })
        val injectedItem = renderedInjected.items.single()
        assertEquals("dsh-chatgpt-subscription", injectedItem.sourceKind)
        assertTrue(OffloadedImages.hasImages(injectedItem.text))
        assertEquals(listOf("sha256:abc"), injectedItem.attachmentList.map { it.attachmentId })
        assertEquals("shot.png", injectedItem.attachmentList.single().name)

        val notice = JobNotice.parse("background job job-123 (bash: my label) finished [status: completed] Read its output with job_output.")!!
        assertEquals("job-123", notice.id)
        assertEquals("bash", notice.kind)
        assertEquals("my label", notice.label)
        assertEquals(JobStatus.Completed, notice.status)
        assertEquals("my label", notice.subject)
        assertTrue(JobNotice.parse("background job j9 [notice truncated] Done; job_output.")!!.isTruncated)
        assertNull(JobNotice.matching("user", "background job j9 [notice truncated] Done; job_output."))

        val framed = "<system-reminder>hello <\\/system-reminder> world</system-reminder>"
        val ic = InjectedContext.parse(framed)!!
        assertEquals(InjectedContext.Kind.SYSTEM_REMINDER, ic.kind)
        assertTrue(ic.body.contains("</system-reminder>"))
        assertTrue(InjectedContext.isInjected("<system-reminder>hi</system-reminder>"))
        val skillText = "<skill_content name=\"pdf\"><skill_instructions># Title\n\nDo things well.</skill_instructions></skill_content>"
        val skill = InjectedContext.parse(skillText)!!
        assertEquals("pdf", skill.title)
        assertEquals(InjectedContext.Kind.SKILL_CONTENT, skill.kind)
    }

    @Test fun usageJobsAndUsageCardRules() {
        val noEst = buildJsonObject {
            put("contextWindow", 128_000)
            put("composition", buildJsonObject { put("system", 10); put("tools", 20); put("messages", 30) })
        }
        val ctxNoEst = UsageContext.parse(noEst)
        assertEquals(128_000, ctxNoEst.contextWindow)
        assertNull(ctxNoEst.composition) // §31.4: composition without estimated:true is not recognized

        val estCtx = UsageContext.parse(buildJsonObject {
            put("modelContextWindow", 1_000_000)
            put("composition", buildJsonObject { put("system", 10); put("tools", 20); put("messages", 30); put("estimated", true) })
        })
        assertEquals(60, estCtx.composition!!.total)
        assertTrue(estCtx.composition!!.estimated)

        fun buckets(i: Int = 0, o: Int = 0, cr: Int = 0, cw: Int = 0, r: Int = 0) = buildJsonObject {
            put("input", i); put("output", o); put("cacheRead", cr); put("cacheWrite", cw); put("reasoning", r)
        }
        val zeroStats = UsageStats.parse(buildJsonObject {
            put("today", buckets()); put("month", buckets())
            put("days", JsonArray(listOf(buildJsonObject { put("day", "2026-01-01"); put("input", 0); put("output", 0); put("cacheRead", 0); put("cacheWrite", 0); put("reasoning", 0) })))
        })!!
        assertEquals(0, zeroStats.days[0].buckets.total) // real zero buckets are preserved

        val badDay = UsageStats.parse(buildJsonObject {
            put("today", buckets()); put("month", buckets())
            put("days", JsonArray(listOf(
                buildJsonObject { put("day", "2026-01-01"); put("input", 1); put("output", 1); put("cacheRead", 0); put("cacheWrite", 0); put("reasoning", 0) },
                buildJsonObject { put("day", "2026-01-02"); put("input", -1); put("output", 1); put("cacheRead", 0); put("cacheWrite", 0); put("reasoning", 0) },
            )))
        })
        assertNull(badDay) // one bad row rejects whole ledger, never silently drops a day
        val unsupportedStats = UsageStatsAnswer.parse(buildJsonObject { put("unsupported", "no-usage-plugin") })
        assertTrue(unsupportedStats is UsageStatsAnswer.Unsupported)

        assertTrue(UsageBalance.parse(buildJsonObject { put("provider", "p"); put("unsupported", "not-deepseek-route") }) is UsageBalance.Unsupported)
        val officialRoutes = dev.dsh.whale.session.model.OfficialBalanceRoutes
        assertTrue(officialRoutes.supports("deepseek"))
        assertTrue(officialRoutes.supports("deepseek-official"))
        assertTrue(officialRoutes.supports("deepseek-account"))
        assertFalse(officialRoutes.supports("magpie"))
        assertNull(UsageBalance.parse(buildJsonObject { put("other", 1) }))

        val totals = UsageTotals().fold(dev.dsh.whale.session.model.UsageUpdate(TokenUsage(inputTokens = 1_000, outputTokens = 200, cacheReadTokens = 500), turn = 1, step = 1))
        assertEquals(1_500, totals.contextTokens)
        assertEquals(1_200, totals.cumulativeTokens)
        assertEquals(200, totals.outputTokens)
        val cardMeasured = UsageCard.build(
            totals,
            UsageContext(contextWindow = 2_000, modelContextWindow = 9_000),
            UsageBalance.Unsupported(dev.dsh.whale.session.model.UsageBalanceRefusal("p", "probe-failed")),
            threshold = 5.0,
        )
        assertEquals("75% of 2.0k", cardMeasured.context!!.percentText)
        assertFalse(cardMeasured.context!!.windowIsDeclared)
        assertNull(cardMeasured.balance)
        assertEquals("¥1.00", UsageCard.amount(1.0, "CNY"))
        assertTrue(UsageCard.amount(1.0, "USD").endsWith("1.00"))
        assertEquals("EUR 1.00", UsageCard.amount(1.0, "EUR"))
        assertTrue(UsageCard.build(totals, null, UsageBalance.Amounts(dev.dsh.whale.session.model.UsageBalanceAmounts("p", "CNY", 2.0, 1.0, 1.0)), 5.0).balance!!.isLow)

        val openStatus = JobStatus.fromRaw("paused-by-host")
        assertTrue(openStatus is JobStatus.Other && !openStatus.isActive && openStatus.word == "paused-by-host")
        assertNull(JobScope.fromRaw("global")) // host has no global scope (§14.1)
        assertNull(JobsBox.parse(buildJsonObject { put("scope", "global"); put("jobs", JsonArray(emptyList())) }))
        val jobJ = JobView.parse(buildJsonObject { put("id", "abcdef123456"); put("kind", "bash"); put("status", "running"); put("label", " ") })!!
        assertTrue(jobJ.title.startsWith("bash ") && jobJ.title.endsWith(jobJ.id.takeLast(8)))

        val s0 = JobsReducer.beginLoad(JobsState(), JobScope.SESSION, "s1")
        val boxA = JobsBox("s1", JobScope.SESSION, listOf(jobJ))
        val s1After = JobsReducer.beginLoad(s0, JobScope.SESSION, "s2")
        val stale = JobsReducer.applyAnswer(s1After, "session:s1", boxA)
        assertFalse(stale.accepted)
        val applied = JobsReducer.applyAnswer(s0, "session:s1", boxA)
        assertTrue(applied.accepted && applied.state.jobs.size == 1)

        val evUnreq = JobsReducer.applyEvent(applied.state, JobsBox("other", JobScope.SESSION, listOf(jobJ)))
        assertFalse(evUnreq.accepted)
        assertEquals(listOf("abcdef123456"), evUnreq.state.jobs.map { it.id })
        val failUnavail = JobsReducer.applyFailure(applied.state, "session:s1", "jobs-unavailable", "no ctx.jobs")
        assertTrue(failUnavail.state.availability.isUnavailable)
        assertNull(failUnavail.state.errorMessage)
        assertFalse("session:s1" in failUnavail.state.requested)

        assertEquals("1.5k", WireSize.tokens(1_500))
        assertEquals("999 B", WireSize.text(999))
    }

    @Test fun workspaceNamesReadWindowsAndPosixPaths() {
        assertEquals("whale", Roster.workspaceShortName("C:\\Users\\A\\Documents\\whale"))
        assertEquals("whale", Roster.workspaceShortName("C:\\Users\\A\\whale\\"))
        assertEquals("proj", Roster.workspaceShortName("/home/me/proj/"))
        assertEquals("odd\\name", Roster.workspaceShortName("/home/me/odd\\name"))
        assertEquals("/", Roster.workspaceShortName("/"))
        assertNull(Roster.workspaceShortName("  "))
    }

    @Test fun composerModelsAttachmentsAndToolImageBookRules() {
        fun effortRow(id: String) = buildJsonObject { put("id", id); put("name", id) }
        val catPayload = buildJsonObject {
            put("current", buildJsonObject { put("provider", "p"); put("model", "m1"); put("reasoningEffort", "low") })
            put("default", buildJsonObject { put("provider", "p"); put("model", "m1") })
            put("groups", JsonArray(listOf(buildJsonObject {
                put("id", "p"); put("name", "P")
                put("models", JsonArray(listOf(
                    buildJsonObject {
                        put("id", "m1"); put("name", "M1"); put("preferredEffort", "obsolete-gear")
                        put("reasoning", buildJsonObject { put("efforts", JsonArray(listOf(effortRow("low"), effortRow("high")))) })
                    },
                    buildJsonObject {
                        put("id", "m2"); put("name", "M2"); put("preferredEffort", "high")
                        put("reasoning", buildJsonObject { put("efforts", JsonArray(listOf(effortRow("low"), effortRow("high")))) })
                    },
                )))
            })))
        }
        val cat = ModelCatalog.parse(catPayload)!!
        assertNull(cat.rememberedEffort("p", "m1")) // stale preferred gear not in ladder is ignored (§10.4)
        assertEquals("high", cat.rememberedEffort("p", "m2"))
        assertNull(ModelCatalog.setRequest("s", "p", "m1", "")["effort"])
        assertEquals("high", ModelCatalog.setRequest("s", "p", "m1", "high").let { (it["effort"] as JsonPrimitive).content })
        val movedPref = cat.replacingPreferredEffort("p", "m2", "low")
        assertEquals("low", movedPref.current.reasoningEffort) // non-current model only writes table
        assertEquals("low", movedPref.choice("p", "m2")!!.preferredEffort)

        assertTrue((ModelCatalog.setEffortRequest("s", "p", "m", "max")["effort"] as JsonPrimitive).content == "max")
        assertEquals("session.setEffort", ModelCatalog.SET_EFFORT_METHOD)

        val png = byteArrayOf(1, 2, 3)
        AttachmentLimits.validate(listOf(DraftAttachment(mediaType = "image/png", data = png, name = "a.png")), "hi")

        fun expectAttachmentReason(expected: AttachmentRejectionReason, list: List<DraftAttachment>) {
            val e = runCatching { AttachmentLimits.validate(list, "hi") }.exceptionOrNull()
            assertTrue("expected AttachmentRejection $expected got $e", e is AttachmentRejection && e.reason == expected)
            assertTrue(e!!.message!!.isNotEmpty())
        }
        expectAttachmentReason(AttachmentRejectionReason.UNSUPPORTED_MEDIA_TYPE, listOf(DraftAttachment(mediaType = "text/plain", data = png)))
        expectAttachmentReason(AttachmentRejectionReason.EMPTY_FILE, listOf(DraftAttachment(mediaType = "image/png", data = ByteArray(0))))
        // 4.8 MB raw -> ~6.4 MB base64 text > 6 MiB per-attachment ceiling (§10.2).
        expectAttachmentReason(AttachmentRejectionReason.OVER_PER_ATTACHMENT_LIMIT, listOf(DraftAttachment(mediaType = "image/png", data = ByteArray(4_800_000))))
        // Two 4 MB raw attachments each <6 MiB base64, together exceed 10 MiB frame ceiling.
        expectAttachmentReason(
            AttachmentRejectionReason.OVER_FRAME_LIMIT,
            listOf(DraftAttachment(mediaType = "image/png", data = ByteArray(4_000_000)), DraftAttachment(mediaType = "image/png", data = ByteArray(4_000_000))),
        )

        // ToolImageBook pure concurrency=2, absolute-path rule, unsupported withdrawal.
        assertFalse(ToolImageBook.isRequestable("relative/x.png"))
        assertTrue(ToolImageBook.isRequestable("C:\\Users\\A\\shot.png"))
        assertTrue(ToolImageBook.isRequestable("D:/work/shot.png"))
        assertTrue(ToolImageBook.isRequestable("\\\\server\\share\\shot.png"))
        assertFalse(ToolImageBook.isRequestable("C:relative.png"))
        assertFalse(ToolImageBook.isRequestable("1:\\relative.png"))
        var st = ToolImageState()
        val m1 = ToolImageBook.enqueue(st, "/a.png")
        val m2 = ToolImageBook.enqueue(m1.state, "/b.png")
        val m3 = ToolImageBook.enqueue(m2.state, "/c.png")
        assertEquals(listOf("/a.png"), m1.toStart)
        assertEquals(listOf("/b.png"), m2.toStart)
        assertTrue(m3.toStart.isEmpty()) // third stays queued while 2 active
        st = m3.state
        assertEquals(2, st.active)
        val f1 = ToolImageBook.finish(st, "/a.png", ToolImageOutcome.Image(BinaryData(byteArrayOf(1))))
        assertEquals(listOf("/c.png"), f1.toStart) // queued third starts after slot frees
        val pending = ToolImageBook.enqueue(f1.state, "/wait.png").state
        val offline = ToolImageBook.onLinkDown(pending)
        assertEquals(pending.generation + 1, offline.generation)
        assertTrue(offline.active == 0 && offline.pending.isEmpty() && offline.queue.isEmpty())
        assertTrue("/a.png" in offline.cache)
        assertEquals(listOf("/b.png"), ToolImageBook.enqueue(offline, "/b.png").toStart)
        val unsup = ToolImageBook.finish(f1.state, "/b.png", ToolImageOutcome.Unsupported)
        assertTrue(unsup.state.hostRefusedMethod)
        assertTrue(unsup.toStart.isEmpty())
        val afterUnsup = ToolImageBook.enqueue(unsup.state, "/d.png")
        assertTrue(afterUnsup.toStart.isEmpty())
        assertTrue(ToolImageBook.presentation(afterUnsup.state, "/d.png", served = true) is ToolImagePresentation.Chip)
    }

    @Test fun cardsRosterAndTopicThreadRules() {
        val basePayload = buildJsonObject {
            put("sessionId", "s1"); put("callId", "c1")
            put("questions", JsonArray(listOf(buildJsonObject { put("id", "q1"); put("question", "Q") })))
        }
        val q0 = Questions.parseRequest(basePayload)!!
        assertEquals("open", q0.state)
        assertEquals("s1/c1", q0.key)
        assertNull(Questions.parseRequest(buildJsonObject { put("callId", "x") }))

        fun listItem(p: JsonObject, key: String? = null) = buildJsonObject {
            put("key", key ?: (p.string("sessionId") + "/" + p.string("callId")))
            put("sessionId", p.string("sessionId") ?: "")
            put("state", p.string("state") ?: "open")
            put("payload", p)
        }
        val settledP = buildJsonObject {
            put("sessionId", "s1"); put("callId", "c3"); put("state", "settled")
        }
        val l = Questions.parseList(buildJsonObject {
            put("questions", JsonArray(listOf(
                listItem(basePayload),
                listItem(basePayload), // duplicate key -> unreadable
                listItem(settledP),    // settled in list -> unreadable
            )))
            put("complete", true)
        })!!
        assertEquals(1, l.rows.size)
        assertEquals(2, l.unreadable)
        assertFalse(l.isUsableForReconciliation)
        val partial = Questions.parseList(buildJsonObject {
            put("questions", JsonArray(listOf(listItem(basePayload))))
            put("complete", false)
        })!!
        assertFalse(partial.isUsableForReconciliation)

        val ap = ApprovalPrompt.parse(buildJsonObject { put("id", "a"); put("sessionId", "s") })
        assertEquals("open", ap.state)
        assertFalse(ap.isSettled)
        assertTrue(ApprovalPrompt.parse(buildJsonObject { put("id", "a"); put("sessionId", "s"); put("state", "settled") }).isSettled)

        assertNull(UISurfaces.parseRequest(buildJsonObject { put("sessionId", "s"); put("callId", "c"); put("html", "<p>x</p>") }))
        assertNull(UISurfaces.parseRequest(buildJsonObject { put("sessionId", "s"); put("callId", "c"); put("state", "continued"); put("html", "") }))
        val ui = UISurfaces.parseRequest(buildJsonObject { put("sessionId", "s"); put("callId", "c"); put("state", "open"); put("html", "<p>x</p>") })!!
        assertEquals("s/c", ui.key)
        assertNull((UISurfaces.eventRequest("s", "c", "submit", null)["event"] as JsonObject)["payload"])
        assertTrue(UISurfaces.isNoLongerLive(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.UI_UNKNOWN, "x"))))
        assertTrue(UISurfaces.isNoLongerLive(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.UI_SETTLED, "x"))))
        assertFalse(UISurfaces.isNoLongerLive(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.INVALID_ARGS, "x"))))
        assertFalse(Questions.isNoLongerAnswerable(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.INVALID_ARGS, "x"))))
        assertTrue(Questions.isNoLongerAnswerable(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.QUESTION_UNKNOWN, "x"))))

        val sessions = listOf(
            RemoteSession("root1", "Inline title", 100.0, agentRunning = false, cwd = "/a/proj"),
            RemoteSession("root2", "", 200.0, agentRunning = false, cwd = "/b/proj"),
            RemoteSession("child", "", 150.0, agentRunning = true, cwd = "/a/proj", parentSessionId = "root1", origin = "subagent"),
            RemoteSession("arch", "Archived", 300.0, agentRunning = false, archived = true),
            RemoteSession("blank", "", 50.0, agentRunning = false, blank = true, cwd = null, archived = false),
        )
        assertEquals("Cached name", Roster.label(sessions[0], mapOf("root1" to "Cached name")))
        assertEquals("Inline title", Roster.label(sessions[0], emptyMap()))
        assertEquals("proj", Roster.label(sessions[1], emptyMap()))
        assertEquals("Untitled session", Roster.label(sessions[4], emptyMap()))
        val sections = Roster.sections(
            sessions,
            RosterQuery(grouping = RosterGrouping.WORKSPACE_TREE, names = mapOf("root1" to "Cached name")),
        )
        // Archived always excluded; blank included by default; unlabeled workspace section present.
        assertFalse(sections.flatMap { it.rows }.any { it.id == "arch" })
        assertTrue(sections.any { it.header is dev.dsh.whale.session.model.RosterSectionHeader.UnlabeledWorkspace })
        val projASection = sections.first { (it.header.title) == "a/proj" }
        val childRow = projASection.rows.first { it.id == "child" }
        assertEquals(1, childRow.depth)
        assertTrue(childRow.agentRunning)
        assertFalse(childRow.subagentRunning)
        assertTrue(projASection.rows.first { it.id == "root1" }.subagentRunning)

        val delta = RowMerge.applyDelta(
            cached = listOf(sessions[0], sessions[1]),
            changed = listOf(sessions[0].copy(title = "Changed"), RemoteSession("new-unknown", "", 1.0, false)),
            removed = listOf("root2"),
        )
        assertTrue("root2" !in delta.rows.map { it.id })
        assertTrue("new-unknown" in delta.unknown)
        assertFalse("root2" in delta.unknown) // a removed row present in the baseline is not unknown
        val removedWins = RowMerge.applyDelta(listOf(sessions[0]), listOf(sessions[0].copy(title = "X")), listOf("root1"))
        assertTrue(removedWins.rows.isEmpty())

        val wr = WireRows(listOf(buildJsonObject { put("id", "a"); put("x", 1) }, buildJsonObject { put("id", "a"); put("x", 2) }))
        wr.fold(listOf(buildJsonObject { put("id", "a"); put("x", 3) }, buildJsonObject { put("id", "b"); put("x", 4) }), listOf("b"))
        assertEquals(3, (wr.array(listOf("a"))!!.single()["x"] as JsonPrimitive).content.toInt())

        val t1 = TopicThread("c1", "p", atSeq = 5L, createdAt = 100.0)
        val t2 = TopicThread("c2", "p", atSeq = null, createdAt = 200.0)
        val t3 = TopicThread("c3", "p", atSeq = 999L, createdAt = 300.0)
        val rows = listOf(TranscriptItem(kind = TranscriptItem.Kind.USER, text = "a", seq = 5L))
        val placements = TopicThreadAnchors.place(listOf(t1, t2, t3), rows)
        val p1 = placements.first { it.thread.id == "c1" }
        assertEquals(0, p1.afterRowIndex)
        assertFalse(p1.anchorMissing)
        assertNull(placements.first { it.thread.id == "c2" }.afterRowIndex)
        assertFalse(placements.first { it.thread.id == "c2" }.anchorMissing)
        assertNull(placements.first { it.thread.id == "c3" }.afterRowIndex)
        assertTrue(placements.first { it.thread.id == "c3" }.anchorMissing)

        var ledger = TopicThreadLedger()
        for (i in 1..205) ledger = ledger.record(TopicThread("t$i", "p", createdAt = i.toDouble()))!!
        assertEquals(200, ledger.threads.size)
        val decoded = TopicThreadLedger.decode(ledger.encoded())
        assertEquals(ledger.threads.map { it.id }, decoded.threads.map { it.id })
    }

    @Test fun transcriptStreamingSnapshotAndHistoryHelpers() {
        assertFalse(StreamingJSON.isPotentiallyComplete("{\"a\":"))
        assertTrue(StreamingJSON.isPotentiallyComplete("{\"a\":1}"))
        assertFalse(StreamingJSON.isPotentiallyComplete("{\"a\":1} trailing"))
        assertFalse(StreamingJSON.isPotentiallyComplete("{\"a\":\"unclosed}"))
        assertTrue(StreamingJSON.isPotentiallyComplete("[1,2]"))

        var rows = emptyList<TranscriptItem>()
        rows = TranscriptStream.appendStreaming(rows, TranscriptItem.Kind.ASSISTANT, "Hello", 0)
        rows = TranscriptStream.appendStreaming(rows, TranscriptItem.Kind.ASSISTANT, " world", 0)
        assertEquals(1, rows.size)
        rows = TranscriptStream.applyToolCallDelta(rows, "c1", "bash", "{\"command\":\"", 0)
        assertFalse(rows.last().streaming) // tool call settles open streaming text row
        rows = TranscriptStream.applyToolCallDelta(rows, "c1", "bash", "ls\"}", 0)
        assertEquals(1, rows.count { it.callId == "c1" })
        assertEquals("{\"command\":\"ls\"}", rows.last { it.callId == "c1" }.text)
        rows = TranscriptStream.applyToolResultDelta(rows, "c1", "ok", false, null, 0)
        assertEquals(1, rows.count { it.callId == "c1" }) // result merged into call row, never appended twice
        assertEquals(ToolCard.Status.OK, rows.last { it.callId == "c1" }.card!!.status)

        val actorAgent = buildJsonObject { put("kind", "agent-message"); put("senderSessionId", "child-9") }
        val snap = buildJsonObject {
            put("lastSeq", 500)
            put("empty", false)
            put("turns", JsonArray(listOf(buildJsonObject {
                put("seq", 1)
                put("entries", JsonArray(listOf(
                    buildJsonObject {
                        put("seq", 1); put("type", "user/message"); put("actor", buildJsonObject {
                            put("kind", "agent"); put("sourceKind", "agent-message"); put("sessionId", "child-9")
                        })
                        put("data", buildJsonObject { put("text", "child says hi"); put("source", actorAgent) })
                    },
                    buildJsonObject {
                        put("seq", 2); put("type", "subagent/catalog")
                        put("data", buildJsonObject { put("childId", "child-9"); put("callId", "call-cat"); put("label", "Helper"); put("mode", "continuable") })
                    },
                    buildJsonObject {
                        put("seq", 3); put("type", "assistant/message")
                        put("data", buildJsonObject {
                            put("turn", 1); put("step", 1)
                            put("usage", buildJsonObject { put("inputTokens", 10); put("outputTokens", 5) })
                            put("message", buildJsonObject {
                                put("content", JsonArray(listOf(
                                    buildJsonObject { put("type", "reasoning"); put("text", "think") },
                                    buildJsonObject { put("type", "text"); put("text", "answer") },
                                )))
                            })
                        })
                    },
                    buildJsonObject {
                        put("seq", 4); put("type", "tool/call")
                        put("data", buildJsonObject { put("callId", "tc9"); put("name", "read"); put("arguments", "{\"file_path\":\"/x\"}") })
                    },
                    buildJsonObject {
                        put("seq", 5); put("type", "tool/result")
                        put("data", buildJsonObject {
                            put("message", buildJsonObject { put("toolCallId", "tc9"); put("isError", false) })
                            put("text", "contents")
                        })
                    },
                    buildJsonObject { put("seq", 6); put("type", "future/unknown"); put("data", buildJsonObject {}) },
                )))
            })))
        }
        val rendered = SnapshotRenderer.render(snap)
        assertEquals(500L, rendered.lastSeq)
        assertEquals(listOf("future/unknown"), rendered.unknownTypes)
        assertEquals(1, rendered.threads.threads.size)
        assertEquals("call-cat", rendered.threads.threads.single().callId)
        assertEquals(1, rendered.threads.threads.single().replies.size)
        val tcRows = rendered.items.filter { it.callId == "tc9" }
        assertEquals(1, tcRows.size)
        assertEquals(ToolCard.Status.OK, tcRows.single().card!!.status)
        val usageRows = rendered.items.filter { it.usage != null }
        assertEquals(1, usageRows.size) // usage attached to first produced assistant block only

        val prefix = listOf(TranscriptItem(kind = TranscriptItem.Kind.TOOL_CALL, text = "{}", callId = "carried-1", toolName = "bash", seq = 1L))
        val merged = SnapshotMerge.merged(
            prefix,
            SnapshotRenderer.Result(emptyList(), 50L, emptyList(), null, SubagentThreads(), listOf(SnapshotRenderer.FoldedResult("carried-1", "out", false, null))),
        )
        assertEquals(1, merged.size)
        assertEquals(ToolCard.Status.OK, merged.single().card!!.status)

        val baseItems = listOf(TranscriptItem(kind = TranscriptItem.Kind.USER, text = "b", seq = 10L))
        val cachedItems = listOf(
            TranscriptItem(kind = TranscriptItem.Kind.USER, text = "old1", seq = 5L),
            TranscriptItem(kind = TranscriptItem.Kind.USER, text = "overlap", seq = 10L),
        )
        val landing = CachedPrefix.landing(baseItems, 20L, cachedItems, 15L)
        assertEquals(listOf("old1", "b"), landing.rows.map { it.text })
        assertFalse(landing.keptOverEmptyBaseline)
        assertTrue(CachedPrefix.landing(emptyList(), 2L, cachedItems, 30L).keptOverEmptyBaseline)

        // Pager rules.
        var pager = HistoryPager.initial(JsonPrimitive(100), true, HistoryMethod.DEEP)
        val b1 = pager.beginNextPage()
        assertEquals(100L, (b1.second as JsonPrimitive).content.toLong())
        val concurrentAttempt = b1.first.beginNextPage()
        assertNull(concurrentAttempt.second) // inFlight blocks concurrent next page
        pager = b1.first.accept(SessionHistory.Page(emptyList(), JsonPrimitive(70), true, emptyList())).first
        assertEquals(70L, (pager.oldestCursor as JsonPrimitive).content.toLong())
        val failDeep = pager.fail(unsupported = true)
        assertEquals(HistoryMethod.LEGACY, failDeep.method)
        assertTrue(failDeep.hasMore)
        assertTrue(failDeep.fail(unsupported = true).unsupported)

        assertFalse(SessionHistory.pageWasBudgetLimited(490_000, 524_288, hostHasMore = true))
        assertTrue(SessionHistory.pageWasBudgetLimited(500_000, 524_288, hostHasMore = false))
        assertTrue(SessionHistory.incrementCannotContinue(100L, buildJsonObject { put("mode", "since"); put("lastSeq", 90) }))
        assertFalse(SessionHistory.incrementCannotContinue(100L, buildJsonObject { put("mode", "reset"); put("lastSeq", 90) }))
        assertEquals(SnapshotCursor.Withheld.OVERLAPPING_LOAD, (SnapshotCursor.decide(true, true, 10) as SnapshotCursor.Decision.Whole).withheld)
        assertEquals(10L, (SnapshotCursor.decide(false, true, 10) as SnapshotCursor.Decision.Since).seq)
        assertTrue(SessionHistory.isUnsupported(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.UNKNOWN_METHOD, "x"))))
        assertTrue(SessionHistory.isTransientBaselineRefusal(BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.SNAPSHOT_TOO_LARGE, "x"))))

        // SubagentThreads concurrent expansion limit 3 closes oldest.
        var threads = SubagentThreads()
        for (id in listOf("c1", "c2", "c3", "c4")) threads = threads.catalog(id, restored = false)
        threads = threads.expand("c1").state
        threads = threads.expand("c2").state
        threads = threads.expand("c3").state
        val fourth = threads.expand("c4")
        assertEquals(listOf("c1"), fourth.closed)
        assertEquals(listOf("c2", "c3", "c4"), fourth.state.expanded)
    }

    @Test fun wireApiCoversAllMethodsWithExactMethodNamesAndFrozenPayloads() = runTest {
        val bridge = FakeSessionBridge()
        val api = SessionWireApi(bridge)
        val att = DraftAttachment(mediaType = "image/png", data = byteArrayOf(1, 2, 3), name = "p.png")

        val cases = listOf<Triple<String, JsonObject, () -> Deferred<Any>>>(
            Triple(ProtocolV1.Method.SESSION_LIST, buildJsonObject {}, wireCall { api.sessionList(null) }),
            Triple(ProtocolV1.Method.SESSION_LIST, buildJsonObject { put("since", "tok-1") }, wireCall { api.sessionList("tok-1") }),
            Triple(ProtocolV1.Method.SESSION_TITLES, buildJsonObject { put("ids", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))) }, wireCall { api.sessionTitles(listOf("a", "b")) }),
            Triple(ProtocolV1.Method.SESSION_SNAPSHOT, buildJsonObject { put("sessionId", "s1"); put("includeWork", true); put("maxBytes", 1572864) }, wireCall { api.sessionSnapshot("s1", 1572864, null) }),
            Triple(ProtocolV1.Method.SESSION_SNAPSHOT, buildJsonObject { put("sessionId", "s1"); put("includeWork", true); put("maxBytes", 1572864); put("sinceSeq", 42L) }, wireCall { api.sessionSnapshot("s1", 1572864, 42L) }),
            Triple(ProtocolV1.Method.SESSION_HISTORY_DEEP, buildJsonObject { put("sessionId", "s1"); put("includeWork", true); put("maxBytes", 2097152); put("before", 90) }, wireCall { api.sessionHistory("s1", JsonPrimitive(90), 2097152, true) }),
            Triple(ProtocolV1.Method.SESSION_HISTORY, buildJsonObject { put("sessionId", "s1"); put("includeWork", true); put("maxBytes", 2097152) }, wireCall { api.sessionHistory("s1", null, 2097152, false) }),
            Triple(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject {
                put("sessionId", "s1"); put("text", "hi"); put("requestId", "req-1")
                put("attachments", JsonArray(listOf(att.wireValue)))
            }, wireCall { api.prompt("s1", "hi", "req-1", listOf(att)) }),
            Triple(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject {
                put("sessionId", "s1"); put("text", "hi"); put("requestId", "req-2")
            }, wireCall { api.prompt("s1", "hi", "req-2", emptyList()) }),
            Triple(ProtocolV1.Method.SESSION_INTERRUPT, buildJsonObject { put("sessionId", "s1") }, wireCall { api.interrupt("s1") }),
            Triple(ProtocolV1.Method.SESSION_PERMISSIONS, buildJsonObject { put("sessionId", "s1") }, wireCall { api.permissions("s1") }),
            Triple(ProtocolV1.Method.SESSION_SET_PERMISSION, buildJsonObject { put("sessionId", "s1"); put("id", "read-only") }, wireCall { api.setPermission("s1", "read-only") }),
            Triple(ProtocolV1.Method.SESSION_MODELS, buildJsonObject { put("sessionId", "s1") }, wireCall { api.models("s1") }),
            Triple(ProtocolV1.Method.SESSION_SET_MODEL, buildJsonObject { put("sessionId", "s1"); put("provider", "p"); put("model", "m") }, wireCall { api.setModel("s1", "p", "m", null) }),
            Triple(ProtocolV1.Method.SESSION_SET_MODEL, buildJsonObject { put("sessionId", "s1"); put("provider", "p"); put("model", "m"); put("effort", "low") }, wireCall { api.setModel("s1", "p", "m", "low") }),
            Triple("session.setEffort", buildJsonObject { put("sessionId", "s1"); put("provider", "p"); put("model", "m"); put("effort", "low") }, wireCall { api.setEffort("s1", "p", "m", "low") }),
            Triple(ProtocolV1.Method.SESSION_ATTACHMENT, buildJsonObject { put("sessionId", "s1"); put("attachmentId", "att1") }, wireCall { api.attachment("s1", "att1") }),
            Triple(ProtocolV1.Method.SESSION_ATTACHMENT_PATH, buildJsonObject { put("sessionId", "s1"); put("path", "/a.png") }, wireCall { api.attachmentPath("s1", "/a.png") }),
            Triple(ProtocolV1.Method.SESSION_RENAME, buildJsonObject { put("sessionId", "s1"); put("title", "T") }, wireCall { api.rename("s1", "T") }),
            Triple(ProtocolV1.Method.SESSION_PIN, buildJsonObject { put("sessionId", "s1") }, wireCall { api.pin("s1") }),
            Triple(ProtocolV1.Method.SESSION_UNPIN, buildJsonObject { put("sessionId", "s1") }, wireCall { api.unpin("s1") }),
            Triple(ProtocolV1.Method.SESSION_ARCHIVE, buildJsonObject { put("sessionId", "s1") }, wireCall { api.archive("s1", false) }),
            Triple(ProtocolV1.Method.SESSION_ARCHIVE, buildJsonObject { put("sessionId", "s1"); put("stopActivity", true) }, wireCall { api.archive("s1", true) }),
            Triple(ProtocolV1.Method.SESSION_UNARCHIVE, buildJsonObject { put("sessionId", "s1") }, wireCall { api.unarchive("s1") }),
            Triple(ProtocolV1.Method.WORKSPACE_LIST, buildJsonObject {}, wireCall { api.workspaceList() }),
            Triple(ProtocolV1.Method.PRESETS_LIST, buildJsonObject {}, wireCall { api.presetsList() }),
            Triple(ProtocolV1.Method.SESSION_CREATE, buildJsonObject { put("workspaceId", "w1"); put("agentPreset", "liangshen") }, wireCall {
                api.createSession(SessionStore.createRequest("w1", "/ignored", "liangshen"))
            }),
            Triple(ProtocolV1.Method.SESSION_FORK, buildJsonObject { put("sessionId", "s1") }, wireCall { api.forkSession("s1", null) }),
            Triple(ProtocolV1.Method.SESSION_FORK, buildJsonObject { put("sessionId", "s1"); put("atSeq", 9L) }, wireCall { api.forkSession("s1", 9L) }),
            Triple(ProtocolV1.Method.APPROVAL_RESOLVE, buildJsonObject { put("id", "ap1"); put("decision", "allowed-once") }, wireCall { api.approvalResolve("ap1", "allowed-once") }),
            Triple(ProtocolV1.Method.QUESTION_ANSWER, buildJsonObject {
                put("sessionId", "s1"); put("callId", "c1")
                put("answers", JsonArray(listOf(buildJsonObject { put("id", "q"); put("selected", JsonArray(listOf(JsonPrimitive("A")))) })))
            }, wireCall { api.questionAnswer("s1", "c1", listOf(QuestionAnswer("q", listOf("A"), null))) }),
            Triple(ProtocolV1.Method.QUESTION_LIST, buildJsonObject {}, wireCall { api.questionList() }),
            Triple(ProtocolV1.Method.JOBS_LIST, buildJsonObject { put("sessionId", "s1") }, wireCall { api.jobsList(JobScope.SESSION, "s1") }),
            Triple(ProtocolV1.Method.JOBS_LIST, buildJsonObject {}, wireCall { api.jobsList(JobScope.UNOWNED, null) }),
            Triple(ProtocolV1.Method.SESSION_COMMANDS, buildJsonObject { put("sessionId", "s1") }, wireCall { api.commands("s1") }),
            Triple(ProtocolV1.Method.SESSION_COMMAND, buildJsonObject { put("sessionId", "s1"); put("line", "/compact") }, wireCall { api.command("s1", "/compact") }),
            Triple(ProtocolV1.Method.USAGE_SESSION, buildJsonObject { put("sessionId", "s1") }, wireCall { api.usageSession("s1") }),
            Triple(ProtocolV1.Method.USAGE_BALANCE, buildJsonObject { put("provider", "deepseek") }, wireCall { api.usageBalance("deepseek") }),
            Triple(ProtocolV1.Method.USAGE_STATS, buildJsonObject { put("days", 60) }, wireCall { api.usageStats(100) }),
            Triple(ProtocolV1.Method.USAGE_STATS, buildJsonObject { put("days", 1) }, wireCall { api.usageStats(0) }),
            Triple(ProtocolV1.Method.USAGE_STATS, buildJsonObject {}, wireCall { api.usageStats(null) }),
            Triple(ProtocolV1.Method.UI_EVENT, buildJsonObject {
                put("sessionId", "s1"); put("callId", "u1")
                put("event", buildJsonObject { put("type", "submit"); put("payload", buildJsonObject { put("v", 1) }) })
            }, wireCall { api.uiEvent(UISurfaces.eventRequest("s1", "u1", "submit", buildJsonObject { put("v", 1) })) }),
            Triple(ProtocolV1.Method.UI_LIST, buildJsonObject {}, wireCall { api.uiList() }),
            Triple(ProtocolV1.Method.PAIR_BEGIN, buildJsonObject { put("token", "tok") }, wireCall { api.pairBegin("tok") }),
            Triple(ProtocolV1.Method.PAIR_FINISH, buildJsonObject { put("devicePubKey", "pk"); put("signature", "sig") }, wireCall { api.pairFinish("pk", "sig") }),
        )
        for ((method, payload, call) in cases) {
            val before = bridge.calls.size
            call().await()
            assertEquals("one frame for " + method, before + 1, bridge.calls.size)
            val recorded = bridge.calls.last()
            assertEquals(method, recorded.method)
            assertEquals("payload mismatch for " + method, payload, recorded.payload)
        }
    }
}
