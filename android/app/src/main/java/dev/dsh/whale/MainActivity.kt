package dev.dsh.whale

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.dsh.whale.ui.WhaleAppRoot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    val deepLink = MutableStateFlow<Uri?>(null)
    val sharedDraftId = MutableStateFlow<String?>(null)
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent, importShare = savedInstanceState == null)
        if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            WhaleAppRoot(
                services = (application as WhaleApplication).services,
                deepLinks = deepLink,
                sharedDraftIds = sharedDraftId,
                onConsumeDeepLink = ::consumeDeepLink,
                onConsumeSharedDraft = ::consumeSharedDraft,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        val app = application as WhaleApplication
        app.services.setAppForeground(true)
        app.core.bridge.appForegrounded()
    }

    override fun onStop() {
        val app = application as WhaleApplication
        app.services.setAppForeground(false)
        app.core.bridge.appBackgrounded()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent, importShare = true)
    }

    /** Used by in-app multi-host todo rows so deep links also switch the bottom tab via WhaleAppRoot. */
    fun openDeepLinkString(raw: String) {
        val target = (application as WhaleApplication).services.routeExternalDeepLink(raw)
        deepLink.value = null
        deepLink.value = Uri.parse(target)
    }

    private fun handleIntent(value: Intent?, importShare: Boolean) {
        value?.data?.let { uri ->
            val services = (application as WhaleApplication).services
            val resolved = services.routeExternalDeepLink(uri.toString())
            deepLink.value = Uri.parse(resolved)
        }
        if (importShare && (value?.action == Intent.ACTION_SEND || value?.action == Intent.ACTION_SEND_MULTIPLE)) {
            val app = application as WhaleApplication
            lifecycleScope.launch {
                runCatching { app.core.shareDrafts.receive(value) }.onSuccess { draft ->
                    if (draft != null) {
                        sharedDraftId.value = draft.id
                        value.action = Intent.ACTION_VIEW
                        value.removeExtra(Intent.EXTRA_TEXT)
                        value.removeExtra(Intent.EXTRA_STREAM)
                    }
                }.onFailure { error ->
                    app.core.log.write("SHARE", "draft import failed: " + error.javaClass.simpleName)
                }
            }
        }
    }

    private fun consumeDeepLink(uri: Uri) {
        if (deepLink.value == uri) deepLink.value = null
        if (intent.data == uri) intent.data = null
    }

    private fun consumeSharedDraft(id: String) {
        if (sharedDraftId.value == id) sharedDraftId.value = null
    }
}
