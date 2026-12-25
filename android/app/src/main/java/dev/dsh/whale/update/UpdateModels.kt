package dev.dsh.whale.update

import dev.dsh.whale.core.bool
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * SemVer x.y.z plus the Android build number (versionCode / -build.N tag suffix).
 * Comparing build numbers breaks ties between legacy releases that all used versionName 0.1.0.
 */
data class AppReleaseVersion(
    val major: Long,
    val minor: Long,
    val patch: Long,
    val preRelease: List<String> = emptyList(),
    val build: Long? = null,
) : Comparable<AppReleaseVersion> {
    val name: String get() = "$major.$minor.$patch" + if (preRelease.isNotEmpty()) "-${preRelease.joinToString(".")}" else ""

    override fun compareTo(other: AppReleaseVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        val pre = comparePreRelease(preRelease, other.preRelease)
        if (pre != 0) return pre
        if (build != null && other.build != null && build != other.build) return build.compareTo(other.build)
        return 0
    }

    fun isNewerThan(other: AppReleaseVersion): Boolean = compareTo(other) > 0

    companion object {
        private val CORE = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$""")
        private val BUILD_SUFFIX = Regex("""-build\.(\d+)$""")

        fun parse(raw: String?, build: Long? = null): AppReleaseVersion? {
            var body = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (body.startsWith("android-v", ignoreCase = true)) body = body.substring("android-v".length)
            val bm = BUILD_SUFFIX.find(body)
            val tagBuild = bm?.groupValues?.get(1)?.toLongOrNull()
            if (bm != null) body = body.substring(0, bm.range.first)
            val m = CORE.matchEntire(body) ?: return null
            val preText = m.groupValues[4]
            val pre = if (preText.isNotEmpty()) preText.split('.') else emptyList()
            if (pre.any { it.isEmpty() }) return null
            return AppReleaseVersion(
                major = m.groupValues[1].toLongOrNull() ?: return null,
                minor = m.groupValues[2].toLongOrNull() ?: return null,
                patch = m.groupValues[3].toLongOrNull() ?: return null,
                preRelease = pre,
                build = build ?: tagBuild,
            )
        }

        fun installed(versionName: String, versionCode: Long): AppReleaseVersion {
            val base = versionName.removeSuffix("-debug")
            return (parse(base) ?: AppReleaseVersion(0, 0, 0)).copy(build = versionCode)
        }

        private fun comparePreRelease(a: List<String>, b: List<String>): Int {
            if (a.isEmpty() || b.isEmpty()) return if (a.isEmpty() == b.isEmpty()) 0 else (if (a.isEmpty()) 1 else -1)
            for (i in 0 until minOf(a.size, b.size)) {
                val l = a[i]
                val r = b[i]
                if (l == r) continue
                val li = l.toLongOrNull()
                val ri = r.toLongOrNull()
                when {
                    li != null && ri != null -> if (li != ri) return li.compareTo(ri)
                    li != null -> return -1
                    ri != null -> return 1
                    else -> { if (l != r) return l.compareTo(r) }
                }
            }
            return a.size.compareTo(b.size)
        }
    }
}

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0,
    val sha256: String? = null,
    val checksumUrl: String? = null,
)

data class AppRelease(
    val tag: String,
    val version: AppReleaseVersion,
    val title: String,
    val notesMarkdown: String,
    val htmlUrl: String,
    val publishedAt: String?,
    val apk: ReleaseAsset,
) {
    val cleanedNotes: String get() = cleanReleaseNotes(notesMarkdown)
}

data class UpdateOffer(val releases: List<AppRelease>) {
    init { require(releases.isNotEmpty()) { "an update offer needs at least one release" } }
    val latest: AppRelease get() = releases.first()
}

sealed interface UpdateCheckOutcome {
    data class Available(val offer: UpdateOffer) : UpdateCheckOutcome
    data class UpToDate(val latest: AppRelease?) : UpdateCheckOutcome
    data class Unavailable(val reason: String) : UpdateCheckOutcome
}

fun normalizeSha256(raw: String?): String? {
    var hex = raw?.trim()?.lowercase(Locale.US) ?: return null
    if (hex.startsWith("sha256:")) hex = hex.substring(7).trim()
    return if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) hex else null
}

/** Parses sha256sum output ("<hex>  name" or "<hex> *name"); prefers the expected file name when given. */
fun parseSha256SumText(text: String, expectedFileName: String? = null): String? {
    val single = normalizeSha256(text.trim())
    if (single != null) return single
    val rows = text.lineSequence().mapNotNull { line ->
        val m = SHA256_SUM_ROW.matchEntire(line.trim()) ?: return@mapNotNull null
        m.groupValues[1].lowercase(Locale.US) to m.groupValues[2]
    }.toList()
    if (expectedFileName != null) rows.firstOrNull { it.second == expectedFileName }?.let { return it.first }
    return rows.firstOrNull()?.first
}

private val SHA256_SUM_ROW = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+?)\s*$""")
private val CHECKSUM_ONLY_LINE = Regex("""^\s*[0-9a-fA-F]{64}\s+\*?\S+\s*$""")
private val RULE_LINE = Regex("""^(?:-{3,}|\*{3,}|_{3,})$""")

/**
 * Removes CI verification boilerplate (checksums, cert digest and boilerplate sentences) so users read changes,
 * not hex strings. Also drops dividers that become orphaned after removing that block.
 */
fun cleanReleaseNotes(markdown: String): String {
    val kept = markdown.replace("\r\n", "\n").lineSequence().map { it.trimEnd() }.filter { raw ->
        val t = raw.trim()
        when {
            t.startsWith("Automated build of ") -> false
            t.startsWith("Unit tests and lint passed.") -> false
            t.startsWith("Signing certificate SHA-256:") -> false
            t.equals("### Verification", ignoreCase = true) -> false
            t == "### 校验信息" -> false
            CHECKSUM_ONLY_LINE.matches(t) -> false
            else -> true
        }
    }.toList()
    val blocks = mutableListOf<String>()
    val current = mutableListOf<String>()
    fun flush() {
        val text = current.joinToString("\n").trim()
        current.clear()
        if (text.isNotEmpty() && !text.lineSequence().all { RULE_LINE.matches(it.trim()) }) blocks.add(text)
    }
    for (line in kept) {
        if (line.isBlank()) flush() else current.add(line)
    }
    flush()
    return blocks.joinToString("\n\n")
}

/** Release asset URLs must be HTTPS; plain HTTP is allowed only for local MockWebServer tests. */
fun isSafeDownloadUrl(url: String): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    return parsed.scheme == "https" || (parsed.scheme == "http" && parsed.host in LOCAL_TEST_HOSTS)
}

private val LOCAL_TEST_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2")

fun isAndroidReleaseTag(tag: String): Boolean = tag.startsWith("android-v", ignoreCase = true)

/**
 * Parses GitHub /repos/{owner}/{repo}/releases JSON. Includes pre-releases (Whale CI publishes pre-releases,
 * so /releases/latest would miss them), skips drafts and non-Android tags, and sorts newest first.
 */
fun parseAndroidReleases(payload: JsonElement): List<AppRelease> {
    val array = payload as? JsonArray ?: throw IllegalArgumentException("GitHub releases response is not a JSON array")
    return array.mapNotNull { (it as? JsonObject)?.let(::parseAndroidRelease) }
        .distinctBy { it.tag }
        .sortedWith { a, b -> b.version.compareTo(a.version) }
}

private fun parseAndroidRelease(row: JsonObject): AppRelease? {
    if (row.bool("draft") == true) return null
    val tag = row.string("tag_name")?.takeIf(::isAndroidReleaseTag) ?: return null
    val version = AppReleaseVersion.parse(tag) ?: return null
    val assets = row["assets"] as? JsonArray ?: return null
    val assetObjects = assets.mapNotNull { it as? JsonObject }
    val candidates = assetObjects.mapNotNull { asset ->
        val name = asset.string("name")?.takeIf { it.endsWith(".apk", ignoreCase = true) && !it.endsWith(".sha256", ignoreCase = true) } ?: return@mapNotNull null
        val url = asset.string("browser_download_url")?.takeIf(::isSafeDownloadUrl) ?: return@mapNotNull null
        Triple(asset, name, url)
    }
    if (candidates.isEmpty()) return null
    val chosen = candidates.sortedWith(
        compareByDescending<Triple<JsonObject, String, String>> { it.second.contains(version.name) }
            .thenByDescending { it.second.startsWith("whale-android-") }
    ).first()
    val (assetObj, apkName, apkUrl) = chosen
    val notes = row.string("body").orEmpty().replace("\r\n", "\n")
    val checksumAsset = assetObjects.firstOrNull { it.string("name") == "$apkName.sha256" }
        ?: assetObjects.firstOrNull { it.string("name") in setOf("SHA256SUMS", "checksums.txt", "sha256sums.txt") }
    val checksumUrl = checksumAsset?.string("browser_download_url")?.takeIf(::isSafeDownloadUrl)
    val digest = normalizeSha256(assetObj.string("digest")) ?: shaFromNotes(notes, apkName)
    val size = assetObj.long("size")?.coerceAtLeast(0) ?: 0L
    val htmlUrl = row.string("html_url")?.takeIf { it.startsWith("https://") || isSafeDownloadUrl(it) }
        ?: "https://github.com/zhu1090093659/whale/releases/tag/$tag"
    return AppRelease(
        tag = tag,
        version = version,
        title = row.string("name")?.trim()?.takeIf { it.isNotEmpty() } ?: tag,
        notesMarkdown = notes,
        htmlUrl = htmlUrl,
        publishedAt = row.string("published_at"),
        apk = ReleaseAsset(apkName, apkUrl, size, digest, checksumUrl),
    )
}

private fun shaFromNotes(body: String, apkName: String): String? {
    for (line in body.lineSequence()) {
        val m = Regex("""^\s*([0-9a-fA-F]{64})\s+\*?(.+?)\s*$""").matchEntire(line) ?: continue
        if (m.groupValues[2] == apkName) return m.groupValues[1].lowercase(Locale.US)
    }
    return null
}

fun evaluateUpdate(allReleases: List<AppRelease>, current: AppReleaseVersion): UpdateCheckOutcome {
    if (allReleases.isEmpty()) return UpdateCheckOutcome.Unavailable("no Android APK releases found")
    val newer = allReleases.filter { it.version.isNewerThan(current) }.sortedWith { a, b -> b.version.compareTo(a.version) }
    return if (newer.isEmpty()) UpdateCheckOutcome.UpToDate(allReleases.firstOrNull()) else UpdateCheckOutcome.Available(UpdateOffer(newer))
}

fun UpdateOffer.toCacheJson(): JsonObject = buildJsonObject {
    putJsonArray("releases") {
        for (r in releases) {
            add(buildJsonObject {
                put("tag", r.tag)
                put("title", r.title)
                put("notes", r.notesMarkdown)
                put("htmlUrl", r.htmlUrl)
                r.publishedAt?.let { put("publishedAt", it) }
                putJsonObject("apk") {
                    put("name", r.apk.name)
                    put("url", r.apk.downloadUrl)
                    put("size", r.apk.sizeBytes)
                    r.apk.sha256?.let { put("sha256", it) }
                    r.apk.checksumUrl?.let { put("checksumUrl", it) }
                }
            })
        }
    }
}

/** Restores a cached offer, dropping any releases that are no longer newer than the running APK. */
fun offerFromCacheJson(json: JsonObject?, current: AppReleaseVersion): UpdateOffer? {
    val rows = json?.get("releases") as? JsonArray ?: return null
    val releases = rows.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val tag = obj.string("tag")?.takeIf(::isAndroidReleaseTag) ?: return@mapNotNull null
        val version = AppReleaseVersion.parse(tag) ?: return@mapNotNull null
        if (!version.isNewerThan(current)) return@mapNotNull null
        val apkObj = obj["apk"] as? JsonObject ?: return@mapNotNull null
        val name = apkObj.string("name") ?: return@mapNotNull null
        val url = apkObj.string("url")?.takeIf(::isSafeDownloadUrl) ?: return@mapNotNull null
        AppRelease(
            tag = tag,
            version = version,
            title = obj.string("title") ?: tag,
            notesMarkdown = obj.string("notes").orEmpty(),
            htmlUrl = obj.string("htmlUrl") ?: "https://github.com/zhu1090093659/whale/releases/tag/$tag",
            publishedAt = obj.string("publishedAt"),
            apk = ReleaseAsset(
                name = name,
                downloadUrl = url,
                sizeBytes = apkObj.long("size") ?: 0L,
                sha256 = normalizeSha256(apkObj.string("sha256")),
                checksumUrl = apkObj.string("checksumUrl")?.takeIf(::isSafeDownloadUrl),
            ),
        )
    }.sortedWith { a, b -> b.version.compareTo(a.version) }
    return releases.takeIf { it.isNotEmpty() }?.let(::UpdateOffer)
}

fun formatByteSize(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

const val MAX_AGGREGATED_NOTE_RELEASES: Int = 20

/** Formats short YYYY-MM-DD from an ISO-8601 timestamp when available. */
fun shortReleaseDate(iso: String?): String? = iso?.takeIf { it.length >= 10 && it[4] == '-' && it[7] == '-' }?.substring(0, 10)

