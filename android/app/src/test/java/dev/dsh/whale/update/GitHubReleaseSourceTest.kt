package dev.dsh.whale.update

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseSourceTest {
    @Test fun requestsReleaseListIncludingPrereleasesAndUserAgent() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val digest = "c".repeat(64)
            val body = """[{"tag_name":"android-v0.2.0-build.40","draft":false,"prerelease":true,"body":"- 自动更新\n","html_url":"https://github.com/zhu1090093659/whale/releases/tag/android-v0.2.0-build.40","assets":[{"name":"whale-android-0.2.0-build.40.apk","size":1024,"digest":"sha256:$digest","browser_download_url":"https://github.com/zhu1090093659/whale/releases/download/android-v0.2.0-build.40/whale-android-0.2.0-build.40.apk"}]}]"""
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            val src = GitHubReleaseSource(defaultUpdateHttpClient(), server.url("/repos/zhu1090093659/whale/releases?per_page=100").toString())
            val outcome = src.check(AppReleaseVersion.installed("0.1.0", 1))
            assertTrue(outcome is UpdateCheckOutcome.Available)
            val req = server.takeRequest()
            assertEquals("/repos/zhu1090093659/whale/releases?per_page=100", req.path)
            assertEquals("application/vnd.github+json", req.getHeader("Accept"))
            assertTrue(req.getHeader("User-Agent")!!.startsWith("Whale-Android/"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun http500ReturnsUnavailableNotException() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(500))
            val src = GitHubReleaseSource(defaultUpdateHttpClient(), server.url("/releases").toString())
            val outcome = src.check(AppReleaseVersion.installed("0.1.0", 1))
            assertTrue(outcome is UpdateCheckOutcome.Unavailable)
            assertEquals("HTTP 500", (outcome as UpdateCheckOutcome.Unavailable).reason)
        } finally {
            server.shutdown()
        }
    }
}
