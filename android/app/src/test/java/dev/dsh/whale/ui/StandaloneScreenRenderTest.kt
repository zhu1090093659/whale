package dev.dsh.whale.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.dsh.whale.CoreContainer
import dev.dsh.whale.PairingAttemptTest
import dev.dsh.whale.R
import dev.dsh.whale.core.StandaloneErrorCode
import dev.dsh.whale.core.StandaloneFailureInfo
import dev.dsh.whale.core.StandaloneRelay
import dev.dsh.whale.core.StandaloneRelayBinding
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.WhaleTopBar
import dev.dsh.whale.ui.theme.WhaleTheme
import java.io.File
import java.security.Security
import java.security.Provider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h900dp-xhdpi")
class StandaloneScreenRenderTest(private val dark: Boolean) {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val routeId: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 5).toByte() })
    private val pin: String = StandaloneRelay.encodeBase64Url(ByteArray(32) { (it + 11).toByte() })

    private fun str(res: Int): String = rule.activity.getString(res)

    private fun render(content: @Composable () -> Unit) {
        lateinit var root: View
        rule.setContent {
            root = LocalView.current
            WhaleTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(WhaleTheme.colors.canvas)) { content() }
            }
        }
        rule.runOnIdle {
            ViewCompat.dispatchApplyWindowInsets(
                root,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 40, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 32))
                    .build(),
            )
        }
    }

    private fun shoot(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread {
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

    @Test fun standaloneQrRequiresConfirmationAndCancelPreservesOriginalHostAndCredentials() {
        val fake = PairingAttemptTest.FakePairingHost()
        val originalOrigin = fake.origin
        val secretToken = "one-time-secret-xyz"
        val publicOrigin = "wss://relay.example.test:8443"
        val qr = "$publicOrigin/ios/v1#token=$secretToken&relay=standalone-v1&route=$routeId"
        var added = false
        render {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                PairingCard(hooks = fake.hooks, onFailure = {}, onSuccess = { added = true })
            }
        }
        rule.onNode(hasText(str(R.string.connection_enter_manually)) and hasClickAction()).performClick()
        rule.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement(qr)
        rule.onNode(hasText(str(R.string.connection_pair_phone)) and hasClickAction()).performClick()

        rule.onNode(hasText("确认个人自建连接")).assertIsDisplayed()
        rule.onAllNodes(hasText(publicOrigin, substring = true)).onFirst().assertIsDisplayed()
        rule.onNode(hasText(routeId)).assertIsDisplayed()
        // Secret token is never rendered anywhere in the confirmation dialog or card.
        rule.onAllNodes(hasText(secretToken, substring = true) and !hasSetTextAction()).assertCountEquals(0)
        assertTrue("no hook may be called before confirmation", fake.events.isEmpty())
        assertEquals(0, fake.pairCalls)
        assertEquals(originalOrigin, fake.origin)
        shoot("standalone-confirm")

        rule.onNode(hasText(str(R.string.connection_cancel)) and hasClickAction()).performClick()
        rule.waitUntil(3_000) { rule.onAllNodes(hasText("确认个人自建连接")).fetchSemanticsNodes().isEmpty() }
        assertTrue("cancel must not invoke any pairing hook", fake.events.isEmpty())
        assertEquals(0, fake.pairCalls)
        assertEquals(originalOrigin, fake.origin)
        assertEquals("token-A", fake.credential?.deviceToken)

        // Confirm path pairs and reaches success.
        rule.onNode(hasText(str(R.string.connection_pair_phone)) and hasClickAction()).performClick()
        rule.onNode(hasText(str(R.string.standalone_confirm_accept)) and hasClickAction()).performClick()
        rule.waitUntil(5_000) { fake.pairCalls == 1 && added }
        assertEquals(publicOrigin, fake.origin)
        shoot("standalone-paired")
    }

    @Test fun domainPinQrShowsLocalizedPinRuleErrorAndIpPinQrShowsPinTrustInDialog() {
        val fake = PairingAttemptTest.FakePairingHost()
        render {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                PairingCard(hooks = fake.hooks, onFailure = {}, onSuccess = {})
            }
        }
        rule.onNode(hasText(str(R.string.connection_enter_manually)) and hasClickAction()).performClick()
        val domainPinQr = "wss://relay.example.test:8443/ios/v1#token=t1&relay=standalone-v1&route=$routeId&pin=$pin"
        rule.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement(domainPinQr)
        rule.onNode(hasText(str(R.string.connection_pair_phone)) and hasClickAction()).performClick()
        rule.onNode(hasText(str(R.string.standalone_err_pin_not_allowed), substring = true)).assertIsDisplayed()
        assertEquals(0, fake.pairCalls)
        assertTrue(fake.events.isEmpty())

        val ipPinQr = "wss://203.0.113.60:9443/ios/v1#token=t2&relay=standalone-v1&route=$routeId&pin=$pin"
        rule.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement(ipPinQr)
        rule.onNode(hasText(str(R.string.connection_pair_phone)) and hasClickAction()).performClick()
        rule.onNode(hasText(str(R.string.standalone_confirm_title))).assertIsDisplayed()
        rule.onNode(hasText(str(R.string.standalone_confirm_trust_pin), substring = true)).assertIsDisplayed()
        rule.onAllNodes(hasText(pin, substring = true) and !hasSetTextAction()).assertCountEquals(0) // pin never printed raw in dialog (only trust description)
        shoot("standalone-confirm-ip-pin")
    }

    @Test fun malformedStandaloneVersionShowsSpecificVersionErrorNotRawTokenOrHandshake() {
        val fake = PairingAttemptTest.FakePairingHost()
        render {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                PairingCard(hooks = fake.hooks, onFailure = {}, onSuccess = {})
            }
        }
        rule.onNode(hasText(str(R.string.connection_enter_manually)) and hasClickAction()).performClick()
        val bad = "wss://relay.example.test/ios/v1#token=secret-abc&relay=standalone-v99&route=$routeId"
        rule.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement(bad)
        rule.onNode(hasText(str(R.string.connection_pair_phone)) and hasClickAction()).performClick()
        rule.onNode(hasText(str(R.string.standalone_err_qr_version), substring = true)).assertIsDisplayed()
        assertEquals(0, fake.pairCalls)
        assertTrue(fake.events.isEmpty())
    }

    @Test fun standaloneDiagnosticsAndRecoveryRowsShowProviderTransportAndAllActions() {
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.org:8443", routeId).validated()
        val route = dev.dsh.whale.core.ActiveRoute(
            candidateId = "c1", origin = binding.publicOrigin, tier = 3, role = "relay",
            transport = "websocket", carrier = "websocket", connectionGeneration = 1, writerGeneration = 1,
            encrypted = true, relayProvider = "standalone-v1", scheduleActive = true,
        )
        val actions = mutableListOf<String>()
        render {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                ListGroup(title = str(R.string.connection_details), footer = str(R.string.standalone_privacy_note)) {
                    StandaloneRouteSummaryRows(route = route, binding = binding)
                }
                StandaloneFailureRecovery(
                    failure = StandaloneFailureInfo(StandaloneErrorCode.ORIGIN_MISMATCH),
                    onReconnect = { actions += "reconnect" },
                    onRescan = { actions += "rescan" },
                    onReturnPrevious = { actions += "return" },
                    onBack = { actions += "back" },
                )
            }
        }
        rule.onNode(hasText(str(R.string.standalone_configured_relay))).assertIsDisplayed()
        rule.onAllNodes(hasText(str(R.string.standalone_provider_label))).onFirst().assertIsDisplayed()
        rule.onNode(hasText(binding.publicOrigin)).assertIsDisplayed()
        rule.onNode(hasText(str(R.string.standalone_transport_label))).assertIsDisplayed()
        rule.onNode(hasText(str(R.string.standalone_route_wss))).assertIsDisplayed()
        rule.onNode(hasText(str(R.string.standalone_aead_value))).assertIsDisplayed()
        rule.onNode(hasText(routeId)).assertIsDisplayed()
        rule.onNode(hasText(str(R.string.standalone_err_origin_mismatch), substring = true)).assertIsDisplayed()
        shoot("standalone-diagnostics")

        rule.onNode(hasText(str(R.string.standalone_action_rescan)) and hasClickAction()).performClick()
        rule.onNode(hasText(str(R.string.standalone_action_reconnect)) and hasClickAction()).performScrollTo().performClick()
        rule.onNode(hasText(str(R.string.standalone_action_return_previous)) and hasClickAction()).performScrollTo().performClick()
        rule.onNode(hasText(str(R.string.standalone_action_back)) and hasClickAction()).performScrollTo().performClick()
        assertEquals(listOf("rescan", "reconnect", "return", "back"), actions)
    }

    @Config(qualifiers = "en-rUS-w320dp-h780dp-xhdpi")
    @Test fun englishNarrowStandaloneDiagnosticsAndRecoveryKeepEveryActionVisible() {
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.org:8443", routeId).validated()
        render {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ListGroup(title = "Connection details") {
                    StandaloneRouteSummaryRows(route = null, binding = binding)
                }
                StandaloneFailureRecovery(
                    failure = StandaloneFailureInfo(StandaloneErrorCode.UNKNOWN_ROUTE),
                    onReconnect = {},
                    onRescan = {},
                    onReturnPrevious = {},
                    onBack = {},
                )
            }
        }
        rule.onNode(hasText("Configured relay")).assertIsDisplayed()
        rule.onAllNodes(hasText("Personal relay")).onFirst().assertIsDisplayed()
        rule.onNode(hasText("Current transport")).assertIsDisplayed()
        val titleBounds = rule.onNode(hasText("Uplink scheduling")).fetchSemanticsNode().boundsInRoot
        val density = rule.activity.resources.displayMetrics.density
        assertTrue("Uplink scheduling label squeezed to ${titleBounds.width}px", titleBounds.width >= 90f * density)
        rule.onNode(hasText("Scan again")).performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("Return to previous host")).performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("Back to settings")).performScrollTo().assertIsDisplayed()
        shoot("standalone-diagnostics-en")
    }

    @Config(qualifiers = "en-rUS-w360dp-h820dp-xhdpi")
    @Test fun englishStandaloneConfirmationDialogShowsEntryAndRouteWithoutToken() {
        val fake = PairingAttemptTest.FakePairingHost()
        val secret = "english-qr-secret-value"
        val qr = "wss://relay.example.test:8443/ios/v1#token=$secret&relay=standalone-v1&route=$routeId"
        render {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                PairingCard(hooks = fake.hooks, onFailure = {}, onSuccess = {})
            }
        }
        rule.onNode(hasText(str(R.string.connection_enter_manually)) and hasClickAction()).performClick()
        rule.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement(qr)
        rule.onNode(hasText(str(R.string.connection_pair_phone)) and hasClickAction()).performClick()
        rule.onNode(hasText("Confirm personal relay connection")).assertIsDisplayed()
        rule.onNode(hasText("wss://relay.example.test:8443")).assertIsDisplayed()
        rule.onNode(hasText(routeId)).assertIsDisplayed()
        rule.onAllNodes(hasText(secret, substring = true) and !hasSetTextAction()).assertCountEquals(0)
        assertTrue(fake.events.isEmpty())
        shoot("standalone-confirm-en")
    }

    @Test fun fullConnectionScreenShowsPersonalRelayBadgeAndLockedOriginHint() {
        val keyStore = object : Provider("AndroidKeyStore", 1.0, "test") {
            init { put("KeyStore.AndroidKeyStore", "org.bouncycastle.jcajce.provider.keystore.bc.BcKeyStoreSpi\$Std") }
        }
        Security.addProvider(keyStore)
        val core = try { CoreContainer(rule.activity) } finally { Security.removeProvider(keyStore.name) }
        val saved = core.snapshotRoutes()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.org:8443", routeId).validated()
        core.applyStandaloneRoute(binding, null)
        try {
            render { ConnectionScreen(core = core, onBack = {}) }
            rule.onNode(hasText("个人自建")).assertIsDisplayed()
            shoot("standalone-connection-entry")
        } finally {
            rule.runOnIdle { core.restoreRoutes(saved) }
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "dark={0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf(true), arrayOf(false))
    }
}