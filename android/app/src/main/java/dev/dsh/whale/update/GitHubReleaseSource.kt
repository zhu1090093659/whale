package dev.dsh.whale.update

import dev.dsh.whale.core.WireJson
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

fun interface UpdateReleaseSource {
    suspend fun check(current: AppReleaseVersion): UpdateCheckOutcome
}

fun defaultUpdateHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS)
    .build()

/** Reads Whale's GitHub Releases feed. Uses /releases (not /latest) because official Android builds are pre-releases. */
class GitHubReleaseSource(
    private val client: OkHttpClient = defaultUpdateHttpClient(),
    private val endpoint: String = DEFAULT_ENDPOINT,
) : UpdateReleaseSource {
    override suspend fun check(current: AppReleaseVersion): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(endpoint)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "Whale-Android/${current.name}")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext UpdateCheckOutcome.Unavailable("HTTP ${response.code}")
                val body = response.body?.string() ?: return@withContext UpdateCheckOutcome.Unavailable("empty response")
                val element = runCatching { WireJson.parseToJsonElement(body) }.getOrNull()
                    ?: return@withContext UpdateCheckOutcome.Unavailable("unreadable JSON")
                try {
                    evaluateUpdate(parseAndroidReleases(element), current)
                } catch (e: IllegalArgumentException) {
                    UpdateCheckOutcome.Unavailable(e.message ?: "unexpected releases payload")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            UpdateCheckOutcome.Unavailable(e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun fetchText(url: String): String? = withContext(Dispatchers.IO) {
        if (!isSafeDownloadUrl(url)) return@withContext null
        val request = Request.Builder().url(url).header("User-Agent", "Whale-Android").get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            response.body?.charStream()?.use { reader ->
                val buffer = CharArray(8192)
                val out = StringBuilder()
                while (out.length < 65_536) {
                    val n = reader.read(buffer, 0, minOf(buffer.size, 65_536 - out.length))
                    if (n < 0) break
                    out.append(buffer, 0, n)
                }
                out.toString()
            }
        }
    }

    companion object {
        const val RELEASES_PAGE = "https://github.com/zhu1090093659/whale/releases"
        const val DEFAULT_ENDPOINT = "https://api.github.com/repos/zhu1090093659/whale/releases?per_page=100"
    }
}
