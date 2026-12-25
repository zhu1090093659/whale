package dev.dsh.whale.update

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateControllerTest {
    private class MemPrefs : UpdatePreferences {
        val map = HashMap<String, Any>()
        override fun getBoolean(key: String, default: Boolean) = map[key] as? Boolean ?: default
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun getLong(key: String, default: Long) = map[key] as? Long ?: default
        override fun putLong(key: String, value: Long) { map[key] = value }
        override fun getString(key: String) = map[key] as? String
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class FakeInstaller : ApkInstalling {
        var canInstall = true
        var launchResult = true
        var failure: UpdateInstallException? = null
        var canOpenSettings = true
        var downloads = 0
        val launched = mutableListOf<File>()
        val files = mutableListOf<File>()

        override suspend fun downloadAndVerify(asset: ReleaseAsset, currentVersionCode: Long, onProgress: (Long, Long?) -> Unit): File {
            downloads++
            onProgress(0, 100)
            onProgress(50, 100)
            failure?.let { throw it }
            val f = File.createTempFile("whale-update-test", ".apk")
            f.writeText("apk")
            files.add(f)
            onProgress(100, 100)
            return f
        }
        override fun canInstallPackages() = canInstall
        override fun openInstallPermissionSettings(): Boolean = canOpenSettings
        override fun launchInstaller(apk: File): Boolean {
            if (launchResult) launched.add(apk)
            return launchResult
        }
        fun cleanup() { files.forEach { it.delete() } }
    }

    private fun asset() = ReleaseAsset("whale.apk", "https://github.com/a.apk", 100, "a".repeat(64))
    private fun release(tag: String, versionName: String, build: Long) = AppRelease(
        tag, AppReleaseVersion.parse(versionName, build)!!, tag, "- $tag 的更新说明", "https://github.com/r/$tag", "2026-12-25T00:00:00Z", asset(),
    )
    private fun offer() = UpdateOffer(listOf(release("android-v0.1.2-build.12", "0.1.2", 12), release("android-v0.1.1-build.11", "0.1.1", 11)))

    private fun controller(
        scope: CoroutineScope,
        prefs: MemPrefs,
        source: UpdateReleaseSource,
        installer: FakeInstaller,
        clock: MutableList<Long>,
        versionName: String = "0.1.0",
        versionCode: Long = 1L,
    ) = UpdateController(scope, source, installer, versionName, versionCode, prefs) { clock[0] }

    @Test fun autoCheckIsThrottledAndSilentOnFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val prefs = MemPrefs()
        val installer = FakeInstaller()
        val clock = mutableListOf(1_700_000_000_000L)
        var calls = 0
        val src = UpdateReleaseSource { calls++; UpdateCheckOutcome.Unavailable("offline") }
        val c = controller(scope, prefs, src, installer, clock)
        c.onAppForeground(); advanceUntilIdle()
        assertEquals(1, calls)
        assertFalse(c.state.value.dialogVisible)
        assertEquals(UpdateCheckStatus.UNAVAILABLE, c.state.value.checkStatus)
        assertNull(c.state.value.offer)

        clock[0] += 30 * 60 * 1000L
        c.onAppForeground(); advanceUntilIdle()
        assertEquals(1, calls)

        clock[0] += UpdateController.AUTO_FAILURE_RETRY_MS
        c.onAppForeground(); advanceUntilIdle()
        assertEquals(2, calls)

        c.setAutoCheckEnabled(false); advanceUntilIdle()
        val afterDisable = calls
        clock[0] += UpdateController.AUTO_CHECK_INTERVAL_MS * 2
        c.onAppForeground(); advanceUntilIdle()
        assertEquals(afterDisable, calls)
        assertFalse(c.state.value.autoCheckEnabled)
        scope.cancel(); c.close()
    }

    @Test fun autoCheckPopsOnceForAvailableUpdateAndAggregatesSkippedVersions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val prefs = MemPrefs()
        val installer = FakeInstaller()
        val clock = mutableListOf(1_700_000_000_000L)
        var calls = 0
        val src = UpdateReleaseSource { calls++; UpdateCheckOutcome.Available(offer()) }
        val c = controller(scope, prefs, src, installer, clock)
        c.onAppForeground(); advanceUntilIdle()
        assertTrue(c.state.value.dialogVisible)
        assertEquals(UpdateDialogOrigin.AUTO, c.state.value.dialogOrigin)
        assertEquals(2, c.state.value.offer!!.releases.size)
        c.dismissDialog()
        assertFalse(c.state.value.dialogVisible)
        c.onAppForeground(); advanceUntilIdle()
        assertFalse(c.state.value.dialogVisible)
        assertEquals(1, calls)

        c.openFromSettings(); advanceUntilIdle()
        assertTrue(c.state.value.dialogVisible)
        assertEquals(1, calls)
        scope.cancel(); c.close()
    }

    @Test fun manualCheckReportsUpToDateAndClearsCachedOffer() = runTest {
        val prefs = MemPrefs()
        prefs.putString("cached_offer_v1", offer().toCacheJson().toString())
        val installer = FakeInstaller()
        val clock = mutableListOf(1_700_000_000_000L)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val src = UpdateReleaseSource { UpdateCheckOutcome.UpToDate(offer().latest) }
        val c = controller(scope, prefs, src, installer, clock)
        assertNotNull(c.state.value.offer)
        c.checkManually(); advanceUntilIdle()
        assertNull(c.state.value.offer)
        assertEquals(UpdateCheckStatus.UP_TO_DATE, c.state.value.checkStatus)
        assertEquals("0.1.2", c.state.value.latestRelease?.version?.name)
        assertEquals("", prefs.getString("cached_offer_v1"))
        scope.cancel(); c.close()
    }

    @Test fun downloadSurvivesSheetDismissAndRecoversThroughInstallPermissionSettings() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val prefs = MemPrefs()
        val installer = FakeInstaller().apply { canInstall = false }
        val clock = mutableListOf(1_700_000_000_000L)
        val src = UpdateReleaseSource { UpdateCheckOutcome.Available(offer()) }
        val c = controller(scope, prefs, src, installer, clock)
        c.openFromSettings(); advanceUntilIdle()
        c.startDownloadAndInstall()
        c.dismissDialog()
        assertFalse(c.state.value.dialogVisible)
        advanceUntilIdle()
        assertTrue(c.state.value.download is UpdateDownloadState.Ready)
        assertFalse(c.state.value.dialogVisible)
        assertTrue(c.state.value.permissionHint)
        assertTrue(installer.launched.isEmpty())

        installer.canInstall = true
        c.openInstallPermissionSettings()
        c.onActivityResumed()
        assertEquals(1, installer.launched.size)
        assertFalse(c.state.value.permissionHint)
        installer.cleanup()
        scope.cancel(); c.close()
    }

    @Test fun checksumFailureSurfacesRetryableErrorWithoutLaunchingInstaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val prefs = MemPrefs()
        val installer = FakeInstaller().apply { failure = UpdateInstallException(InstallFailureKind.CHECKSUM_MISMATCH) }
        val clock = mutableListOf(1_700_000_000_000L)
        val src = UpdateReleaseSource { UpdateCheckOutcome.Available(offer()) }
        val c = controller(scope, prefs, src, installer, clock)
        c.checkManually()
        advanceUntilIdle()
        c.startDownloadAndInstall()
        advanceUntilIdle()
        val failed = c.state.value.download as UpdateDownloadState.Failed
        assertEquals(InstallFailureKind.CHECKSUM_MISMATCH, failed.kind)
        assertTrue(installer.launched.isEmpty())
        scope.cancel(); c.close()
    }

    @Test fun cacheIsRestoredAndFilteredByInstalledVersion() = runTest {
        val prefs = MemPrefs()
        prefs.putString("cached_offer_v1", offer().toCacheJson().toString())
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val installer = FakeInstaller()
        val clock = mutableListOf(1_700_000_000_000L)
        val src = UpdateReleaseSource { UpdateCheckOutcome.Unavailable("offline") }
        val c = controller(scope, prefs, src, installer, clock, versionName = "0.1.1", versionCode = 11L)
        assertEquals(1, c.state.value.offer!!.releases.size)
        assertEquals("0.1.2", c.state.value.offer!!.latest.version.name)
        val c2 = controller(scope, prefs, src, installer, clock, versionName = "0.1.2", versionCode = 12L)
        assertNull(c2.state.value.offer)
        scope.cancel(); c.close(); c2.close()
    }
}
