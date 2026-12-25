package dev.dsh.whale.update

import dev.dsh.whale.core.WireJson
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDomainTest {
    private fun releaseJson(
        tag: String,
        apkUrl: String = "https://github.com/zhu1090093659/whale/releases/download/$tag/whale-android.apk",
        apkName: String = "whale-android.apk",
        draft: Boolean = false,
        body: String = "- 改进会话体验",
        digest: String? = null,
        checksumName: String? = "$apkName.sha256",
    ): String {
        val digestField = digest?.let { ",\"digest\":\"$it\"" }.orEmpty()
        val checksumObj = checksumName?.let { ",{\"name\":\"$it\",\"size\":70,\"browser_download_url\":\"https://github.com/zhu1090093659/whale/releases/download/$tag/$it\"}" }.orEmpty()
        return """{"tag_name":"$tag","draft":$draft,"prerelease":true,"name":"Whale $tag","body":${JsonPrimitive(body)},"html_url":"https://github.com/zhu1090093659/whale/releases/tag/$tag","published_at":"2026-12-25T12:00:00Z","assets":[{"name":"$apkName","size":2048,"browser_download_url":"$apkUrl"$digestField}$checksumObj]}"""
    }

    private fun parse(vararg json: String) = WireJson.parseToJsonElement("[${json.joinToString(",")}]")

    @Test fun versionComparisonUsesNumbersPrereleaseAndBuildNumbers() {
        val legacy = AppReleaseVersion.installed("0.1.0", 5)
        val b8 = AppReleaseVersion.parse("android-v0.1.0-build.8")!!
        val b12 = AppReleaseVersion.parse("android-v0.1.0-build.12")!!
        assertEquals(12L, b12.build)
        assertEquals("0.1.0", b12.name)
        assertTrue(b8.isNewerThan(legacy))
        assertTrue(b12.isNewerThan(b8))
        assertFalse(legacy.isNewerThan(b8))
        assertTrue(AppReleaseVersion.parse("0.1.10")!!.isNewerThan(AppReleaseVersion.parse("0.1.9")!!))
        assertTrue(AppReleaseVersion.parse("0.1.1")!!.isNewerThan(AppReleaseVersion.parse("0.1.0-build.999")!!))
        assertTrue(AppReleaseVersion.parse("0.1.0")!!.isNewerThan(AppReleaseVersion.parse("0.1.0-rc.1")!!))
        assertTrue(AppReleaseVersion.parse("0.1.0-rc.1")!!.isNewerThan(AppReleaseVersion.parse("0.1.0-beta.2")!!))
        assertTrue(AppReleaseVersion.parse("0.1.0-beta.2")!!.isNewerThan(AppReleaseVersion.parse("0.1.0-beta.1")!!))
        assertTrue(AppReleaseVersion.installed("0.1.0-debug", 9).name == "0.1.0")
    }

    @Test fun aggregatesEverySkippedAndroidReleaseAndStripsBoilerplate() {
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val body = "## What's Changed\n* fix: 修好了 bug\n\n---\nAutomated build of abc for Android 12 or newer.\n\nUnit tests and lint passed. This build has not been accepted.\nSigning certificate SHA-256: `AAAA`"
        val raw = parse(
            releaseJson("android-v0.1.2-build.15", body = body, digest = "sha256:$shaA"),
            releaseJson("android-v0.1.1-build.12", body = "- 更新说明 B\n$shaB  whale-android.apk"),
            releaseJson("android-v0.1.0-build.8", body = "- 历史同名构建说明"),
            releaseJson("android-v0.1.0-build.5", body = "- 当前已安装版本，不应出现"),
            releaseJson("android-v0.2.0-build.99", draft = true),
            releaseJson("ios-v9.9.9-build.99"),
        )
        val all = parseAndroidReleases(raw)
        assertEquals(listOf("0.1.2", "0.1.1", "0.1.0", "0.1.0"), all.map { it.version.name })
        val outcome = evaluateUpdate(all, AppReleaseVersion.installed("0.1.0", 5))
        assertTrue(outcome is UpdateCheckOutcome.Available)
        val offer = (outcome as UpdateCheckOutcome.Available).offer
        assertEquals(3, offer.releases.size)
        assertEquals("0.1.2", offer.latest.version.name)
        val cleaned = offer.latest.cleanedNotes
        assertTrue(cleaned.contains("修好了 bug"))
        assertFalse(cleaned.contains("Signing certificate"))
        assertFalse(cleaned.contains("Automated build"))
        assertFalse(cleaned.contains("Unit tests and lint"))
        assertFalse(cleaned.contains("---"))
        assertFalse(offer.releases[1].cleanedNotes.contains(shaB))
        assertEquals(shaA, offer.latest.apk.sha256)
        assertNotNull(offer.releases[1].apk.sha256)
    }

    @Test fun rejectsInsecureAssetUrlsAndNeverFalselyReportsUpToDateWhenNothingParsed() {
        val bad = parse(
            releaseJson("android-v0.1.5-build.20", apkUrl = "http://evil.example.com/app.apk"),
            releaseJson("android-v0.1.5-build.20", apkUrl = "file:///sdcard/app.apk"),
        )
        val parsed = parseAndroidReleases(bad)
        assertTrue(parsed.isEmpty())
        assertTrue(evaluateUpdate(parsed, AppReleaseVersion(0, 1, 0)) is UpdateCheckOutcome.Unavailable)
        assertTrue(isSafeDownloadUrl("http://127.0.0.1:8080/app.apk"))
        assertTrue(isSafeDownloadUrl("https://github.com/a.apk"))
        assertFalse(isSafeDownloadUrl("http://github.com/a.apk"))
    }

    @Test fun sha256HelpersAndChecksumFormatsWork() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc".toByteArray()))
        val hexA = "a".repeat(64)
        val hexB = "B".repeat(64)
        assertEquals(hexB.lowercase(), parseSha256SumText("$hexA  other.apk\n$hexB *target.apk\n", "target.apk"))
        assertEquals(hexA, parseSha256SumText("$hexA  other.apk\n$hexB *target.apk\n", "other.apk"))
        assertEquals(hexB.lowercase(), parseSha256SumText("$hexB  target.apk\n", "target.apk"))
        assertEquals(hexA, parseSha256SumText(hexA))
        assertNull(normalizeSha256("short"))
        assertTrue(certificateDigestsOverlap(setOf("AA:BB"), setOf("aabb")))
        assertFalse(certificateDigestsOverlap(setOf("aabb"), setOf("ccdd")))
        assertEquals("12.0 MB", formatByteSize(12L * 1024 * 1024))
    }

    @Test fun cachedOfferRoundTripsAndDropsReleasesAlreadyInstalled() {
        val all = parseAndroidReleases(parse(releaseJson("android-v0.1.3-build.20"), releaseJson("android-v0.1.2-build.19")))
        val offer = (evaluateUpdate(all, AppReleaseVersion.installed("0.1.1", 10)) as UpdateCheckOutcome.Available).offer
        val restored = offerFromCacheJson(offer.toCacheJson(), AppReleaseVersion.installed("0.1.1", 10))!!
        assertEquals(2, restored.releases.size)
        assertEquals(offer.latest.apk.sha256, restored.latest.apk.sha256)
        assertNull(offerFromCacheJson(offer.toCacheJson(), AppReleaseVersion.installed("0.1.3", 20)))
        assertTrue(evaluateUpdate(all, AppReleaseVersion.installed("0.1.3", 20)) is UpdateCheckOutcome.UpToDate)
    }
}
