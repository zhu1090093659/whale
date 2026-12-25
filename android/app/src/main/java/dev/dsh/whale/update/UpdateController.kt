package dev.dsh.whale.update

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

interface UpdatePreferences {
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getLong(key: String, default: Long): Long
    fun putLong(key: String, value: Long)
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

class SharedPreferencesUpdatePreferences(context: Context) : UpdatePreferences {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)
    override fun putLong(key: String, value: Long) { prefs.edit().putLong(key, value).apply() }
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }

    companion object { const val PREFS_NAME = "whale.updates.v1" }
}

enum class UpdateCheckStatus { IDLE, UP_TO_DATE, UNAVAILABLE }
enum class UpdateDialogOrigin { AUTO, MANUAL }

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    data class Running(val receivedBytes: Long, val totalBytes: Long?, val verifying: Boolean = false) : UpdateDownloadState
    data class Ready(val filePath: String, val forTag: String) : UpdateDownloadState
    data class Failed(val kind: InstallFailureKind, val detail: String? = null, val forTag: String) : UpdateDownloadState
}

data class UpdateUiState(
    val currentVersionName: String,
    val currentVersionCode: Long,
    val autoCheckEnabled: Boolean = true,
    val checking: Boolean = false,
    val lastCheckedAt: Long? = null,
    val checkStatus: UpdateCheckStatus = UpdateCheckStatus.IDLE,
    val checkErrorDetail: String? = null,
    val latestRelease: AppRelease? = null,
    val offer: UpdateOffer? = null,
    val offerIsCached: Boolean = false,
    val download: UpdateDownloadState = UpdateDownloadState.Idle,
    val dialogVisible: Boolean = false,
    val dialogOrigin: UpdateDialogOrigin = UpdateDialogOrigin.MANUAL,
    val permissionHint: Boolean = false,
) {
    val hasUpdate: Boolean get() = offer != null
}

/**
 * Application-scoped update state machine. Auto checks are throttled and never pop errors; manual checks open the sheet
 * and report every outcome. Downloads keep running when the sheet is dismissed.
 */
class UpdateController(
    private val scope: CoroutineScope,
    private val source: UpdateReleaseSource,
    private val installer: ApkInstalling,
    currentVersionName: String,
    private val currentVersionCode: Long,
    private val prefs: UpdatePreferences,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val currentVersion = AppReleaseVersion.installed(currentVersionName, currentVersionCode)
    private val checkLock = Any()
    private val prefsLock = Any()
    private val autoPromptedTags = LinkedHashSet<String>()
    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    @Volatile private var awaitingPermission = false

    private val _state = MutableStateFlow(
        run {
            val cachedOffer = synchronized(prefsLock) {
                prefs.getString(KEY_CACHED_OFFER)?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching { prefsJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()?.let { obj -> offerFromCacheJson(obj, currentVersion) }
                }
            }
            UpdateUiState(
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                autoCheckEnabled = synchronized(prefsLock) { prefs.getBoolean(KEY_AUTO_CHECK, true) },
                lastCheckedAt = synchronized(prefsLock) { prefs.getLong(KEY_LAST_SUCCESS, 0L).takeIf { it > 0L } },
                offer = cachedOffer,
                offerIsCached = cachedOffer != null,
                latestRelease = cachedOffer?.latest,
                checkStatus = UpdateCheckStatus.IDLE,
            )
        },
    )
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    fun onAppForeground() {
        startCheck(force = false, manual = false)
    }

    fun setAutoCheckEnabled(enabled: Boolean) {
        synchronized(prefsLock) { prefs.putBoolean(KEY_AUTO_CHECK, enabled) }
        _state.update { it.copy(autoCheckEnabled = enabled) }
        if (enabled) startCheck(force = true, manual = false)
    }

    /** Opens the update sheet immediately; checks right away when no cached offer is already on screen. */
    fun openFromSettings() {
        val hadOffer = _state.value.offer != null
        _state.update { it.copy(dialogVisible = true, dialogOrigin = UpdateDialogOrigin.MANUAL) }
        if (!hadOffer) startCheck(force = true, manual = true)
    }

    fun openUpdatePrompt() {
        _state.update { it.copy(dialogVisible = true, dialogOrigin = UpdateDialogOrigin.MANUAL) }
    }

    fun checkManually() = startCheck(force = true, manual = true)

    fun dismissDialog() {
        _state.update { it.copy(dialogVisible = false) }
    }

    fun startDownloadAndInstall() {
        val offer = _state.value.offer ?: return
        val download = _state.value.download
        if (download is UpdateDownloadState.Running) return
        if (download is UpdateDownloadState.Ready && download.forTag == offer.latest.tag && java.io.File(download.filePath).isFile) {
            attemptInstall(java.io.File(download.filePath))
            return
        }
        downloadJob?.cancel()
        downloadJob = scope.launch {
            val expectedSize = offer.latest.apk.sizeBytes.takeIf { it > 0L }
            _state.update { it.copy(download = UpdateDownloadState.Running(0L, expectedSize, verifying = false), permissionHint = false) }
            try {
                val file = installer.downloadAndVerify(offer.latest.apk, currentVersionCode) { received, total ->
                    _state.update { st ->
                        val cur = st.download
                        if (cur is UpdateDownloadState.Running) {
                            st.copy(download = cur.copy(receivedBytes = received, totalBytes = total ?: cur.totalBytes, verifying = false))
                        } else st
                    }
                }
                _state.update { it.copy(download = UpdateDownloadState.Ready(file.absolutePath, offer.latest.tag)) }
                attemptInstall(file)
            } catch (ce: CancellationException) {
                _state.update { st -> if (st.download is UpdateDownloadState.Running) st.copy(download = UpdateDownloadState.Idle) else st }
                throw ce
            } catch (e: UpdateInstallException) {
                _state.update { it.copy(download = UpdateDownloadState.Failed(e.kind, e.message, offer.latest.tag)) }
            } catch (t: Throwable) {
                _state.update { it.copy(download = UpdateDownloadState.Failed(InstallFailureKind.UNKNOWN, t.message, offer.latest.tag)) }
            }
        }
    }

    fun installReady() {
        val ready = _state.value.download as? UpdateDownloadState.Ready ?: return
        val file = java.io.File(ready.filePath)
        if (file.isFile) attemptInstall(file)
        else _state.update { it.copy(download = UpdateDownloadState.Idle) }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.update { st -> if (st.download is UpdateDownloadState.Running) st.copy(download = UpdateDownloadState.Idle) else st }
    }

    fun openInstallPermissionSettings() {
        awaitingPermission = true
        _state.update { it.copy(permissionHint = true) }
        installer.openInstallPermissionSettings()
    }

    fun onActivityResumed() {
        if (!awaitingPermission) return
        awaitingPermission = false
        if (!installer.canInstallPackages()) return
        val ready = _state.value.download as? UpdateDownloadState.Ready ?: run {
            _state.update { it.copy(permissionHint = false) }
            return
        }
        val file = java.io.File(ready.filePath)
        if (file.isFile) attemptInstall(file)
    }

    fun close() {
        checkJob?.cancel()
        downloadJob?.cancel()
    }

    private fun attemptInstall(file: java.io.File) {
        if (!installer.canInstallPackages()) {
            _state.update { it.copy(permissionHint = true) }
            return
        }
        val launched = installer.launchInstaller(file)
        if (launched) {
            _state.update { it.copy(permissionHint = false) }
        } else {
            val tag = (_state.value.download as? UpdateDownloadState.Ready)?.forTag ?: _state.value.offer?.latest?.tag.orEmpty()
            _state.update { it.copy(download = UpdateDownloadState.Failed(InstallFailureKind.INSTALLER_UNAVAILABLE, null, tag)) }
        }
    }

    private fun startCheck(force: Boolean, manual: Boolean) {
        synchronized(checkLock) {
            if (checkJob?.isActive == true) {
                if (manual) _state.update { it.copy(dialogVisible = true, dialogOrigin = UpdateDialogOrigin.MANUAL) }
                return
            }
            val now = nowMillis()
            if (!manual) {
                if (!_state.value.autoCheckEnabled) return
                val lastSuccess = synchronized(prefsLock) { prefs.getLong(KEY_LAST_SUCCESS, 0L) }
                val lastFailure = synchronized(prefsLock) { prefs.getLong(KEY_LAST_FAILURE, 0L) }
                if (!force && lastSuccess > 0L && now - lastSuccess in 0 until AUTO_CHECK_INTERVAL_MS) return
                if (!force && lastFailure > 0L && now - lastFailure in 0 until AUTO_FAILURE_RETRY_MS) return
            }
            if (manual) _state.update { it.copy(dialogVisible = true, dialogOrigin = UpdateDialogOrigin.MANUAL) }
            _state.update { it.copy(checking = true) }
            checkJob = scope.launch {
                val outcome = try {
                    source.check(currentVersion)
                } catch (ce: CancellationException) {
                    _state.update { it.copy(checking = false) }
                    throw ce
                } catch (t: Throwable) {
                    UpdateCheckOutcome.Unavailable(t.message ?: t.javaClass.simpleName)
                }
                val at = nowMillis()
                when (outcome) {
                    is UpdateCheckOutcome.Available -> {
                        synchronized(prefsLock) {
                            prefs.putLong(KEY_LAST_SUCCESS, at)
                            prefs.putString(KEY_CACHED_OFFER, outcome.offer.toCacheJson().toString())
                        }
                        _state.update { st ->
                            st.copy(
                                checking = false,
                                lastCheckedAt = at,
                                checkStatus = UpdateCheckStatus.IDLE,
                                checkErrorDetail = null,
                                offer = outcome.offer,
                                offerIsCached = false,
                                latestRelease = outcome.offer.latest,
                            )
                        }
                        if (!manual && autoPromptedTags.add(outcome.offer.latest.tag)) {
                            _state.update { st ->
                                if (!st.dialogVisible) st.copy(dialogVisible = true, dialogOrigin = UpdateDialogOrigin.AUTO) else st
                            }
                        }
                    }
                    is UpdateCheckOutcome.UpToDate -> {
                        synchronized(prefsLock) {
                            prefs.putLong(KEY_LAST_SUCCESS, at)
                            prefs.putString(KEY_CACHED_OFFER, "")
                        }
                        _state.update { st ->
                            st.copy(
                                checking = false,
                                lastCheckedAt = at,
                                checkStatus = UpdateCheckStatus.UP_TO_DATE,
                                checkErrorDetail = null,
                                offer = null,
                                offerIsCached = false,
                                latestRelease = outcome.latest,
                            )
                        }
                    }
                    is UpdateCheckOutcome.Unavailable -> {
                        synchronized(prefsLock) { prefs.putLong(KEY_LAST_FAILURE, at) }
                        _state.update { st ->
                            st.copy(
                                checking = false,
                                checkStatus = UpdateCheckStatus.UNAVAILABLE,
                                checkErrorDetail = outcome.reason,
                                offerIsCached = st.offer != null,
                            )
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val AUTO_FAILURE_RETRY_MS = 60L * 60L * 1000L
        private const val KEY_AUTO_CHECK = "auto_check_enabled"
        private const val KEY_LAST_SUCCESS = "last_success_at"
        private const val KEY_LAST_FAILURE = "last_failure_at"
        private const val KEY_CACHED_OFFER = "cached_offer_v1"
        
        private val prefsJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    }
}
