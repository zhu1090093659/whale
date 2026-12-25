package dev.dsh.whale.ui.account

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountProvider
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.AppleOAuthRequest
import dev.dsh.whale.account.AppleSignInFailure
import dev.dsh.whale.account.AppleWebOAuth
import dev.dsh.whale.account.AppleWebOAuthConfig
import dev.dsh.whale.account.AuthProviders
import dev.dsh.whale.account.GitHubOAuth
import dev.dsh.whale.account.GitHubOAuthRequest
import dev.dsh.whale.account.GitHubSignInFailure
import dev.dsh.whale.account.HostLedger
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.PairingVault
import dev.dsh.whale.account.RelayAnnouncement
import dev.dsh.whale.account.ServiceAddressStore
import dev.dsh.whale.account.SignInMethods
import dev.dsh.whale.account.VaultBridge
import dev.dsh.whale.account.AccountTier
import dev.dsh.whale.account.billing.BillingStore
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private sealed interface PendingAccountOAuth {
    val linking: Boolean
    val redirectUri: String
    val authorizeUrl: String

    data class GitHub(val request: GitHubOAuthRequest, override val linking: Boolean) : PendingAccountOAuth {
        override val redirectUri: String get() = request.redirectUri
        override val authorizeUrl: String get() = request.authorizeUrl
    }

    data class Apple(val request: AppleOAuthRequest, override val linking: Boolean) : PendingAccountOAuth {
        override val redirectUri: String get() = request.redirectUri
        override val authorizeUrl: String get() = request.authorizeUrl
    }
}

private data class AppleTokenAttempt(
    val identityToken: String,
    val rawNonce: String,
    val linking: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountSettingsRoute(
    accountStore: AccountStore,
    serviceAddresses: ServiceAddressStore,
    billingStore: BillingStore?,
    vaultBridge: VaultBridge?,
    activityProvider: () -> Activity?,
    onOpenOAuth: (String) -> Unit,
    modifier: Modifier = Modifier,
    oauthCallback: Uri? = null,
    onOAuthCallbackConsumed: (Uri) -> Unit = {},
    pairingVault: PairingVault? = null,
    hostLedger: HostLedger? = null,
    appleOAuthConfig: AppleWebOAuthConfig = AppleWebOAuthConfig(),
    githubClientId: String = GitHubOAuth.DEFAULT_CLIENT_ID,
    githubRedirectUri: String = GitHubOAuth.REDIRECT_URI,
    onRequestPairing: (() -> Unit)? = null,
    onHostChanged: ((PairedHost) -> Unit)? = null,
    onActiveHostCleared: (() -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountState by accountStore.state.collectAsState()
    val accountEntitlement by accountStore.entitlement.collectAsState()
    val isBusy by accountStore.isBusy.collectAsState()
    val accountFailure by accountStore.failure.collectAsState()
    val identities by accountStore.identities.collectAsState()
    val providers by accountStore.providers.collectAsState()
    val providersError by accountStore.providersError.collectAsState()
    val pushRelay by accountStore.pushRelay.collectAsState()
    val lastRelayGrantError by accountStore.lastRelayGrantError.collectAsState()

    val methods = SignInMethods(
        providers ?: AuthProviders.APPLE_ONLY,
        buildHasGitHubApp = GitHubOAuth.isConfigured(githubClientId),
    )
    val signedIn = accountState is AccountState.SignedIn
    val sessionToken = (accountState as? AccountState.SignedIn)?.session?.token
    val accountBaseUrl = accountStore.api?.baseUrl?.toString()?.trimEnd('/') ?: serviceAddresses.accountService.trimEnd('/')

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var pendingOAuth by remember { mutableStateOf<PendingAccountOAuth?>(null) }
    var oauthWaitingLabel by remember { mutableStateOf<String?>(null) }
    var oauthCompleting by remember { mutableStateOf(false) }
    var oauthCompletingText by remember { mutableStateOf<String?>(null) }
    var oauthError by remember { mutableStateOf<String?>(null) }
    var oauthNotice by remember { mutableStateOf<String?>(null) }
    var appleRetryAttempt by remember { mutableStateOf<AppleTokenAttempt?>(null) }
    var lastAutoCallback by remember { mutableStateOf<String?>(null) }
    var showOAuthPaste by remember { mutableStateOf(false) }
    var profileRefreshing by remember { mutableStateOf(false) }
    var localActionError by remember { mutableStateOf<String?>(null) }
    var unlinkTarget by remember { mutableStateOf<AccountProvider?>(null) }
    var showDeleteAccount by remember { mutableStateOf(false) }
    var deleteDialogError by remember { mutableStateOf<String?>(null) }

    fun launchAccount(onError: (Throwable) -> Unit = { e -> localActionError = resolveAccountError(context, e) }, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }

    fun openExternalUrl(url: String) {
        localActionError = null
        val custom = onOpenUrl
        if (custom != null) {
            try {
                custom(url)
            } catch (e: Exception) {
                localActionError = resolveAccountError(context, e)
            }
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            val activity = activityProvider()
            if (activity != null) activity.startActivity(intent)
            else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            localActionError = context.getString(R.string.account_ui_no_browser_for_url_format, url)
        } catch (e: Exception) {
            localActionError = resolveAccountError(context, e)
        }
    }

    fun beginOAuth(provider: AccountProvider, linking: Boolean) {
        if (oauthCompleting || isBusy) return
        accountStore.clearFailure()
        oauthError = null
        oauthNotice = null
        localActionError = null
        launchAccount(onError = { e ->
            pendingOAuth = null
            oauthWaitingLabel = null
            oauthError = resolveAccountError(context, e)
        }) {
            try {
                when (provider) {
                    AccountProvider.GITHUB -> {
                        val request = GitHubOAuth.begin(
                            clientId = githubClientId,
                            redirectUri = githubRedirectUri,
                            usePkce = false,
                        )
                        pendingOAuth = PendingAccountOAuth.GitHub(request, linking)
                        oauthWaitingLabel = "GitHub"
                        onOpenOAuth(request.authorizeUrl)
                    }
                    AccountProvider.APPLE -> {
                        val request = AppleWebOAuth.begin(appleOAuthConfig)
                        pendingOAuth = PendingAccountOAuth.Apple(request, linking)
                        oauthWaitingLabel = "Apple"
                        onOpenOAuth(request.authorizeUrl)
                    }
                }
            } catch (e: CancellationException) {
                pendingOAuth = null
                oauthWaitingLabel = null
                throw e
            } catch (e: Exception) {
                pendingOAuth = null
                oauthWaitingLabel = null
                throw e
            }
        }
    }

    suspend fun handleCallbackSuspend(rawInput: String, attempt: PendingAccountOAuth, fromManual: Boolean) {
        oauthError = null
        oauthNotice = null
        when (attempt) {
            is PendingAccountOAuth.GitHub -> {
                val normalized = AccountUiLogic.normalizedCallbackInput(rawInput, attempt.request.redirectUri)
                if (!AccountUiLogic.isRedirectTarget(normalized, attempt.request.redirectUri)) {
                    if (fromManual) oauthError = context.getString(R.string.account_ui_link_not_for_format, attempt.request.redirectUri)
                    return
                }
                val code: String = try {
                    GitHubOAuth.codeFromCallback(normalized, attempt.request.state, attempt.request.redirectUri)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failure = GitHubOAuth.failure(e)
                    when (failure) {
                        GitHubSignInFailure.Cancelled -> {
                            oauthNotice = failure.userMessage
                            pendingOAuth = null
                            oauthWaitingLabel = null
                        }
                        GitHubSignInFailure.StateMismatch -> {
                            oauthNotice = context.getString(R.string.account_ui_gh_older_callback_notice)
                        }
                        else -> {
                            oauthError = failure.userMessage
                            if (failure is GitHubSignInFailure.Denied || failure is GitHubSignInFailure.NoCode) {
                                pendingOAuth = null
                                oauthWaitingLabel = null
                            }
                        }
                    }
                    return
                }
                oauthWaitingLabel = null
                oauthCompleting = true
                oauthCompletingText = context.getString(if (attempt.linking) R.string.account_ui_linking_github else R.string.account_ui_signing_in_github)
                try {
                    if (attempt.linking) {
                        accountStore.linkGitHub(code, attempt.request.redirectUri)
                        oauthNotice = context.getString(R.string.account_ui_github_linked_notice)
                    } else {
                        accountStore.signInWithGitHub(code, attempt.request.redirectUri, attempt.request.pkce?.verifier)
                        oauthNotice = context.getString(R.string.account_ui_signed_in_github)
                    }
                    pendingOAuth = null
                    accountStore.clearFailure()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    oauthError = GitHubOAuth.failure(e).userMessage
                    pendingOAuth = null
                    oauthWaitingLabel = null
                } finally {
                    oauthCompleting = false
                    oauthCompletingText = null
                }
            }
            is PendingAccountOAuth.Apple -> {
                if (!fromManual && !AccountUiLogic.isRedirectTarget(rawInput, attempt.request.redirectUri)) return
                val parsed = try {
                    if (AccountUiLogic.isAppleFormPost(rawInput)) {
                        AppleWebOAuth.parseFormPost(rawInput, attempt.request)
                    } else {
                        AppleWebOAuth.parseCallback(rawInput, attempt.request)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    when {
                        e is AppleSignInFailure.Cancelled -> {
                            oauthNotice = e.userMessage
                            pendingOAuth = null
                            oauthWaitingLabel = null
                        }
                        e is AppleSignInFailure.StateMismatch && !fromManual -> {
                            oauthNotice = context.getString(R.string.account_ui_apple_older_callback_notice)
                        }
                        else -> {
                            oauthError = (e as? AppleSignInFailure)?.userMessage ?: resolveAccountError(context, e)
                            if (e is AppleSignInFailure.Denied || e is AppleSignInFailure.MissingIdentityToken) {
                                pendingOAuth = null
                                oauthWaitingLabel = null
                            }
                        }
                    }
                    return
                }
                appleRetryAttempt = AppleTokenAttempt(parsed.identityToken, parsed.rawNonce, attempt.linking)
                oauthWaitingLabel = null
                oauthCompleting = true
                oauthCompletingText = context.getString(if (attempt.linking) R.string.account_ui_linking_apple else R.string.account_ui_signing_in_apple)
                try {
                    if (attempt.linking) {
                        accountStore.linkApple(parsed.identityToken, parsed.rawNonce)
                        oauthNotice = context.getString(R.string.account_ui_apple_linked_notice)
                    } else {
                        accountStore.signIn(parsed.identityToken, parsed.rawNonce)
                        oauthNotice = context.getString(R.string.account_ui_signed_in_apple)
                    }
                    appleRetryAttempt = null
                    pendingOAuth = null
                    accountStore.clearFailure()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    oauthError = resolveAccountError(context, e)
                    pendingOAuth = null
                    oauthWaitingLabel = null
                } finally {
                    oauthCompleting = false
                    oauthCompletingText = null
                }
            }
        }
    }

    val rememberedIntentUrl = remember { activityProvider()?.intent?.data?.toString() }
    val incomingCallback = oauthCallback?.toString() ?: rememberedIntentUrl
    DisposableEffect(incomingCallback, scope) {
        val candidate = incomingCallback
        val isNew = candidate != null && candidate != lastAutoCallback
        if (isNew) lastAutoCallback = candidate
        val pending = pendingOAuth
        val job = if (isNew && candidate != null && pending != null &&
            AccountUiLogic.isRedirectTarget(candidate, pending.redirectUri)
        ) {
            scope.launch {
                try {
                    handleCallbackSuspend(candidate, pending, fromManual = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    oauthError = resolveAccountError(context, e)
                    oauthCompleting = false
                    oauthCompletingText = null
                } finally {
                    if (candidate == oauthCallback?.toString()) oauthCallback?.let(onOAuthCallbackConsumed)
                }
            }
        } else {
            if (isNew && candidate != null && pending == null &&
                (AccountUiLogic.isRedirectTarget(candidate, appleOAuthConfig.redirectUri) ||
                    AccountUiLogic.isRedirectTarget(candidate, githubRedirectUri))
            ) {
                oauthNotice = context.getString(R.string.account_ui_stale_sign_in_link_notice)
                if (candidate == oauthCallback?.toString()) oauthCallback?.let(onOAuthCallbackConsumed)
            }
            null
        }
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(accountStore, accountBaseUrl, scope) {
        val job = scope.launch {
            try {
                accountStore.loadProviders()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // AccountStore publishes providersError for provider discovery failures.
            }
        }
        onDispose {
            job.cancel()
        }
    }

    DisposableEffect(accountStore, sessionToken, scope) {
        val job = if (sessionToken != null) {
            scope.launch {
                try {
                    accountStore.refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (accountStore.failure.value == null) localActionError = resolveAccountError(context, e)
                }
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(billingStore, scope) {
        billingStore?.startTransactionObserver(scope)
        onDispose {
            billingStore?.stopTransactionObserver()
        }
    }

    val profileUser = (accountState as? AccountState.SignedIn)?.session?.user
    val avatarInitial = (profileUser?.displayName?.takeIf { it.isNotBlank() }
        ?: profileUser?.email?.takeIf { it.isNotBlank() } ?: "W").first().uppercase()

    val banners: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            (accountFailure ?: localActionError)?.let { message ->
                InlineNotice(
                    message,
                    error = true,
                    onDismiss = {
                        localActionError = null
                        accountStore.clearFailure()
                    },
                )
            }
            oauthError?.let { message ->
                InlineNotice(message, error = true, onDismiss = { oauthError = null })
            }
            if (oauthNotice != null && oauthError == null) {
                InlineNotice(oauthNotice.orEmpty(), error = false, onDismiss = { oauthNotice = null })
            }
            if (oauthCompleting) {
                InlineNotice(oauthCompletingText ?: stringResource(R.string.account_ui_completing_sign_in), error = false, progress = true)
            }
        }
    }

    val signInContent: @Composable () -> Unit = {
        AccountSignInCard(
            accountState = accountState,
            providers = providers,
            providersError = providersError,
            methods = methods,
            methodsLoading = providers == null && providersError == null,
            isBusy = isBusy,
            pendingOAuthUrl = pendingOAuth?.takeIf { !it.linking }?.authorizeUrl,
            pendingOAuthLabel = oauthWaitingLabel?.takeIf { pendingOAuth?.linking == false },
            appleRetryAvailable = appleRetryAttempt != null && appleRetryAttempt?.linking == false,
            onStartOAuth = { provider -> beginOAuth(provider, linking = false) },
            onCancelOAuth = {
                pendingOAuth = null
                oauthWaitingLabel = null
                oauthError = null
            },
            onPasteCallback = { showOAuthPaste = true },
            onRetryApple = {
                val attempt = appleRetryAttempt
                if (attempt != null) {
                    launchAccount(onError = { e -> oauthError = resolveAccountError(context, e) }) {
                        accountStore.signIn(attempt.identityToken, attempt.rawNonce)
                        appleRetryAttempt = null
                        oauthError = null
                        oauthNotice = context.getString(R.string.account_ui_signed_in_apple)
                    }
                }
            },
            onRetryProviders = {
                launchAccount { accountStore.loadProviders() }
            },
            onOpenSettings = { selectedTab = 3 },
            onOpenExternal = ::openExternalUrl,
            legalBaseUrl = accountBaseUrl,
        )
    }

    val profileContent: @Composable () -> Unit = {
        AccountProfileCard(
            accountState = accountState,
            entitlementTier = accountEntitlement?.tier,
            avatarInitial = avatarInitial,
            refreshing = profileRefreshing || isBusy,
            onRefresh = {
                if (!profileRefreshing) {
                    profileRefreshing = true
                    localActionError = null
                    launchAccount(onError = { e -> localActionError = resolveAccountError(context, e) }) {
                        try { accountStore.refresh() } finally { profileRefreshing = false }
                    }
                }
            },
            onShowServers = { selectedTab = 3 },
        )
    }

    val linkedContent: @Composable () -> Unit = {
        if (signedIn) {
            AccountLinkedIdentitiesCard(
                identities = identities,
                methods = methods,
                isBusy = isBusy || oauthCompleting,
                pendingLinkUrl = pendingOAuth?.takeIf { it.linking }?.authorizeUrl,
                pendingLinkLabel = if (pendingOAuth?.linking == true) oauthWaitingLabel else null,
                appleRetryAvailable = appleRetryAttempt != null && appleRetryAttempt?.linking == true,
                onLinkProvider = { provider -> beginOAuth(provider, linking = true) },
                onUnlinkProvider = { provider -> unlinkTarget = provider },
                onCancelOAuth = {
                    pendingOAuth = null
                    oauthWaitingLabel = null
                    oauthError = null
                },
                onPasteCallback = { showOAuthPaste = true },
                onRetryApple = {
                    val attempt = appleRetryAttempt
                    if (attempt != null) {
                        launchAccount(onError = { e -> oauthError = resolveAccountError(context, e) }) {
                            accountStore.linkApple(attempt.identityToken, attempt.rawNonce)
                            appleRetryAttempt = null
                            oauthError = null
                            oauthNotice = context.getString(R.string.account_ui_apple_linked_notice)
                        }
                    }
                },
            )
        }
    }

    val sessionActionsContent: @Composable () -> Unit = {
        if (signedIn) {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.account_ui_session), style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(
                        enabled = !isBusy,
                        onClick = {
                            localActionError = null
                            launchAccount(onError = { e -> localActionError = resolveAccountError(context, e) }) {
                                accountStore.signOut()
                                vaultBridge?.reset()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.account_ui_sign_out)) }
                    OutlinedButton(
                        enabled = !isBusy,
                        onClick = {
                            deleteDialogError = null
                            showDeleteAccount = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.account_ui_delete_account), color = MaterialTheme.colorScheme.error) }
                    Text(
                        stringResource(R.string.account_ui_delete_account_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    val relayContent: @Composable () -> Unit = {
        RelayGrantCard(
            signedIn = signedIn,
            tierTitle = accountEntitlement?.tier?.title ?: "Free",
            followsRelay = signedIn && RelayAnnouncement.permits(true, accountEntitlement?.tier),
            pushTicketExpiry = AccountUiLogic.formatEpochMillis(pushRelay?.expiresAtEpochMs),
            pushTicketActive = (pushRelay?.expiresAtEpochMs ?: 0L) > System.currentTimeMillis(),
            relayError = lastRelayGrantError,
            onCheckGrant = { onDone ->
                launchAccount(onError = { e ->
                    localActionError = resolveAccountError(context, e)
                    onDone(null)
                }) {
                    val grant = accountStore.relayGrant()
                    val errorAfter = accountStore.lastRelayGrantError.value
                    onDone(
                        when {
                            grant != null -> context.getString(R.string.account_ui_relay_grant_issued_notice)
                            errorAfter != null -> null
                            !accountStore.followsRelayAnnouncement -> context.getString(R.string.account_ui_no_relay_grant_entitlement)
                            else -> context.getString(R.string.account_ui_no_relay_grant_issued)
                        },
                    )
                }
            },
        )
    }

    val serverContent: @Composable () -> Unit = {
        AccountServerSection(
            serviceAddresses = serviceAddresses,
            accountStore = accountStore,
            vaultBridge = vaultBridge,
        )
    }

    val planContent: @Composable () -> Unit = {
        AccountSubscriptionSection(
            accountStore = accountStore,
            serviceAccountOrigin = accountBaseUrl,
            billingStore = billingStore,
            activityProvider = activityProvider,
            onOpenUrl = onOpenUrl,
        )
    }

    val vaultContent: @Composable () -> Unit = {
        AccountVaultSection(
            accountStore = accountStore,
            vaultBridge = vaultBridge,
            explicitVault = pairingVault,
            explicitLedger = hostLedger,
            activityProvider = activityProvider,
            onRequestPairing = onRequestPairing,
            onHostChanged = onHostChanged,
            onActiveHostCleared = onActiveHostCleared,
        )
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                CenterAlignedTopAppBar(
                    title = { Text(stringResource(R.string.account_ui_account_and_subscription)) },
                    actions = {
                        TextButton(
                            enabled = !isBusy && signedIn,
                            onClick = {
                                launchAccount {
                                    accountStore.refresh()
                                    billingStore?.syncEntitlement()
                                }
                            },
                        ) { Text(stringResource(R.string.account_ui_refresh)) }
                    },
                )
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth < 840.dp) {
                        TabRow(selectedTabIndex = selectedTab) {
                            val labelAccount = stringResource(R.string.account_ui_tab_account)
                            val labelPlan = stringResource(R.string.account_ui_tab_plan)
                            val labelVault = stringResource(R.string.account_ui_tab_vault)
                            val labelServers = stringResource(R.string.account_ui_tab_servers)
                            val labels = listOf(labelAccount, labelPlan, labelVault, labelServers)
                            labels.forEachIndexed { index, label ->
                                Tab(
                                    selected = selectedTab == index,
                                    onClick = { selectedTab = index },
                                    text = { Text(label) },
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { insets ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(insets).background(MaterialTheme.colorScheme.background)) {
            val wide = maxWidth >= 840.dp
            if (wide) {
                Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    banners()
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Column(
                            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            if (signedIn) {
                                profileContent()
                                linkedContent()
                                sessionActionsContent()
                            } else {
                                signInContent()
                            }
                            serverContent()
                            relayContent()
                        }
                        Column(
                            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            planContent()
                            vaultContent()
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    if (accountFailure != null || localActionError != null || oauthError != null || oauthNotice != null || oauthCompleting) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) { banners() }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (selectedTab) {
                            0 -> Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                if (signedIn) {
                                    profileContent()
                                    linkedContent()
                                    sessionActionsContent()
                                    relayContent()
                                } else {
                                    signInContent()
                                    if (accountState is AccountState.NotConfigured) serverContent()
                                }
                            }
                            1 -> Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                            ) { planContent() }
                            2 -> Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                            ) { vaultContent() }
                            else -> Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                            ) { serverContent() }
                        }
                    }
                }
            }
        }
    }

    if (unlinkTarget != null) {
        val provider = unlinkTarget
        AlertDialog(
            onDismissRequest = { unlinkTarget = null },
            title = { Text(stringResource(R.string.account_ui_unlink_title_format, provider?.title.orEmpty())) },
            text = { Text(stringResource(R.string.account_ui_unlink_message_format, provider?.title.orEmpty())) },
            confirmButton = {
                TextButton(
                    enabled = !isBusy,
                    onClick = {
                        val target = provider
                        if (target != null) {
                            unlinkTarget = null
                            launchAccount(onError = { e -> localActionError = resolveAccountError(context, e) }) {
                                accountStore.unlink(target)
                            }
                        }
                    },
                ) { Text(stringResource(R.string.account_ui_unlink), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { unlinkTarget = null }) { Text(stringResource(R.string.account_ui_cancel)) } },
        )
    }

    if (showDeleteAccount) {
        AlertDialog(
            onDismissRequest = { if (!isBusy) showDeleteAccount = false },
            title = { Text(stringResource(R.string.account_ui_delete_account_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.account_ui_delete_account_dialog_message))
                    if (isBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    deleteDialogError?.let { Text(localizedAccountText(it) ?: it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isBusy,
                    onClick = {
                        launchAccount(onError = { e -> deleteDialogError = resolveAccountError(context, e) }) {
                            try {
                                accountStore.deleteAccount()
                                vaultBridge?.reset()
                                showDeleteAccount = false
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                deleteDialogError = resolveAccountError(context, e)
                            }
                        }
                    },
                ) { Text(stringResource(R.string.account_ui_delete_account), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !isBusy, onClick = { showDeleteAccount = false }) { Text(stringResource(R.string.account_ui_cancel)) } },
        )
    }

    if (showOAuthPaste) {
        var pasted by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showOAuthPaste = false },
            title = { Text(stringResource(R.string.account_ui_paste_sign_in_callback_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (pendingOAuth == null) stringResource(R.string.account_ui_start_sign_in_first)
                        else stringResource(R.string.account_ui_paste_redirect_hint_format, if (pendingOAuth is PendingAccountOAuth.Apple) "whale://auth/apple" else "whale://auth/github"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = pasted,
                        onValueChange = { pasted = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        enabled = pendingOAuth != null && !oauthCompleting,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pendingOAuth != null && pasted.isNotBlank() && !oauthCompleting,
                    onClick = {
                        val attempt = pendingOAuth
                        if (attempt != null) {
                            val raw = pasted
                            showOAuthPaste = false
                            launchAccount(onError = { e -> oauthError = resolveAccountError(context, e) }) {
                                handleCallbackSuspend(raw, attempt, fromManual = true)
                            }
                        }
                    },
                ) { Text(stringResource(R.string.account_ui_verify_and_continue)) }
            },
            dismissButton = { TextButton(onClick = { showOAuthPaste = false }) { Text(stringResource(R.string.account_ui_cancel)) } },
        )
    }
}

@Composable
private fun AccountProfileCard(
    accountState: AccountState,
    entitlementTier: AccountTier?,
    avatarInitial: String,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onShowServers: () -> Unit,
) {
    SectionCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (accountState) {
                is AccountState.SignedIn -> {
                    val user = accountState.session.user
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(48.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(avatarInitial, color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                user.displayName?.takeIf { it.isNotBlank() } ?: user.email?.takeIf { it.isNotBlank() } ?: stringResource(R.string.account_ui_signed_in_fallback),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (!user.displayName.isNullOrBlank() && !user.email.isNullOrBlank()) {
                                Text(user.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                                StatusPill(entitlementTier?.let { accountTierDisplayTitle(it) } ?: stringResource(R.string.account_ui_checking), MaterialTheme.colorScheme.primary)
                                if (user.emailIsPrivate) {
                                    StatusPill(stringResource(R.string.account_ui_private_relay), MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    Text(
                        stringResource(R.string.account_ui_session_expires_format, AccountUiLogic.formatEpochSeconds(accountState.session.expiresAtEpochSeconds) ?: stringResource(R.string.account_ui_unknown_time)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(enabled = !refreshing, onClick = onRefresh) {
                        Text(stringResource(if (refreshing) R.string.account_ui_refreshing else R.string.account_ui_refresh_profile))
                    }
                }
                AccountState.SignedOut -> {
                    Text(stringResource(R.string.account_ui_not_signed_in), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.account_ui_session_inactive_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                AccountState.NotConfigured -> {
                    Text(stringResource(R.string.account_ui_account_service_not_configured), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.account_ui_account_store_no_api_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onShowServers) { Text(stringResource(R.string.account_ui_configure_server)) }
                }
            }
        }
    }
}

@Composable
private fun RelayGrantCard(
    signedIn: Boolean,
    tierTitle: String,
    followsRelay: Boolean,
    pushTicketExpiry: String?,
    pushTicketActive: Boolean,
    relayError: String?,
    onCheckGrant: ((String?) -> Unit) -> Unit,
) {
    var checking by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    val tierDisplayTitle = if (tierTitle.equals("Free", ignoreCase = true)) stringResource(R.string.account_ui_free) else tierTitle
    SectionCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.account_ui_relay_and_push_relay), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                StatusPill(
                    when {
                        followsRelay -> stringResource(R.string.account_ui_relay_eligible)
                        signedIn && !tierTitle.equals("Free", ignoreCase = true) -> stringResource(R.string.account_ui_plus_pro)
                        else -> stringResource(R.string.account_ui_sign_in)
                    },
                    if (followsRelay) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                when {
                    followsRelay -> stringResource(R.string.account_ui_relay_tier_permits_format, tierDisplayTitle)
                    signedIn -> stringResource(R.string.account_ui_relay_tier_not_permits_format, tierDisplayTitle)
                    else -> stringResource(R.string.account_ui_relay_sign_in_hint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                when {
                    pushTicketExpiry == null -> stringResource(R.string.account_ui_push_ticket_none)
                    pushTicketActive -> stringResource(R.string.account_ui_push_ticket_expires_format, pushTicketExpiry.orEmpty())
                    else -> stringResource(R.string.account_ui_push_ticket_expired_format, pushTicketExpiry.orEmpty())
                },
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                enabled = signedIn && !checking,
                onClick = {
                    if (!checking) {
                        checking = true
                        statusText = null
                        onCheckGrant { result ->
                            statusText = result
                            checking = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (checking) R.string.account_ui_checking_relay_grant else R.string.account_ui_check_relay_grant)) }
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            relayError?.let { InlineNotice(it, error = true) }
            statusText?.let { InlineNotice(it, error = false) }
        }
    }
}
