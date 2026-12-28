package dev.dsh.whale.session

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Parsed whale:// routes, matching iOS RemoteKit DeepLink cases.
 *
 * Canonical wire shapes:
 * - whale://                 -> Root
 * - whale://root             -> Root (explicit alias accepted on Android)
 * - whale://session/<id>?aid=<approvalId> -> Session (aid focuses a specific approval card)
 * - whale://new?workspace=&preset= -> New
 * - whale://answer?session=&key=   -> Answer
 * - whale://send?draft=      -> Send (draft is the share-draft identifier, no '/')
 * - whale://running?focus=   -> Running
 */
sealed interface DeepLink {
    val routeName: String

    data object Root : DeepLink {
        override val routeName: String get() = "root"
    }

    data class Session(val id: String, val approvalId: String? = null) : DeepLink {
        override val routeName: String get() = "session"
    }

    data class New(val workspace: String? = null, val preset: String? = null) : DeepLink {
        override val routeName: String get() = "new"
    }

    data class Answer(val sessionId: String, val key: String) : DeepLink {
        override val routeName: String get() = "answer"
    }

    data class Send(val draft: String) : DeepLink {
        override val routeName: String get() = "send"
    }

    data class Running(val focus: String? = null) : DeepLink {
        override val routeName: String get() = "running"
    }

    companion object {
        const val SCHEME = "whale"
        const val MAXIMUM_IDENTIFIER_LENGTH = 200

        @Throws(DeepLinkError::class)
        fun parse(text: String): DeepLink = DeepLinkParser.parse(text)

        fun parseOrNull(text: String): DeepLink? = DeepLinkParser.parseOrNull(text)

        fun sessionUrl(sessionId: String, approvalId: String? = null): String {
            val base = "whale://session/" + percentEncodePart(sessionId)
            return if (approvalId.isNullOrEmpty()) base else "$base?aid=" + percentEncodePart(approvalId)
        }

        private fun percentEncodePart(raw: String): String = buildString {
            for (b in raw.toByteArray(StandardCharsets.UTF_8)) {
                val v = b.toInt() and 0xff
                val ch = v.toChar()
                if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch in "-_.~") append(ch)
                else append('%').append(v.toString(16).uppercase().padStart(2, '0'))
            }
        }
    }
}

sealed class DeepLinkError(message: String) : Exception(message) {
    data object NotWhale : DeepLinkError("url scheme is not whale")

    data class MalformedUrl(val url: String) : DeepLinkError("malformed deep link URL: $url")

    data class UnknownRoute(val route: String) : DeepLinkError("unknown whale route: $route")

    data class MissingParameter(val field: String) : DeepLinkError("missing deep link parameter: $field")

    data class InvalidParameter(val field: String, val value: String) :
        DeepLinkError("invalid deep link parameter $field: $value")

    data class DuplicateParameter(val field: String) :
        DeepLinkError("duplicate deep link parameter: $field")

    data class UnsupportedForm(val path: String) :
        DeepLinkError("unsupported deep link path form: $path")

    data class MismatchedKey(val session: String, val key: String) :
        DeepLinkError("answer key $key does not belong to session $session")
}

/** Standalone, pure-Kotlin parser (no Android framework or java.net.URI host quirks). */
object DeepLinkParser {

    @Throws(DeepLinkError::class)
    fun parse(text: String): DeepLink {
        val colon = text.indexOf(':')
        if (colon <= 0 || !validScheme(text.substring(0, colon))) throw DeepLinkError.MalformedUrl(text)
        val scheme = text.substring(0, colon)
        if (!scheme.equals(DeepLink.SCHEME, ignoreCase = true)) throw DeepLinkError.NotWhale

        val afterScheme = text.substring(colon + 1)
        val hashIndex = afterScheme.indexOf('#')
        val withoutFragment = if (hashIndex >= 0) afterScheme.substring(0, hashIndex) else afterScheme

        val host: String
        val tail: String
        if (withoutFragment.startsWith("//")) {
            val afterSlashes = withoutFragment.substring(2)
            val slashIdx = afterSlashes.indexOf('/')
            val queryIdx = afterSlashes.indexOf('?')
            val end = when {
                slashIdx < 0 && queryIdx < 0 -> afterSlashes.length
                slashIdx < 0 -> queryIdx
                queryIdx < 0 -> slashIdx
                else -> minOf(slashIdx, queryIdx)
            }
            host = try {
                percentDecode(afterSlashes.substring(0, end))
            } catch (e: DeepLinkError.MalformedUrl) {
                throw DeepLinkError.MalformedUrl(text)
            }
            tail = afterSlashes.substring(end)
        } else {
            host = ""
            tail = withoutFragment
        }

        val queryMark = tail.indexOf('?')
        val rawPath = if (queryMark >= 0) tail.substring(0, queryMark) else tail
        val rawQuery = if (queryMark >= 0) tail.substring(queryMark + 1) else null

        val decodedPath = try {
            percentDecode(rawPath)
        } catch (e: DeepLinkError.MalformedUrl) {
            throw DeepLinkError.MalformedUrl(text)
        }
        val segments = decodedPath.split('/').filter { it.isNotEmpty() }

        val parameters = try {
            Parameters(parseQuery(rawQuery))
        } catch (e: DeepLinkError.MalformedUrl) {
            throw DeepLinkError.MalformedUrl(text)
        }

        if (host.isEmpty()) {
            if (segments.isEmpty()) return DeepLink.Root
            throw DeepLinkError.UnknownRoute(text)
        }

        return when (host.lowercase()) {
            "root" -> {
                if (segments.isNotEmpty()) throw DeepLinkError.UnsupportedForm(rawPath)
                DeepLink.Root
            }
            "session" -> {
                if (segments.size > 1) throw DeepLinkError.UnsupportedForm(rawPath)
                val raw = segments.firstOrNull() ?: throw DeepLinkError.MissingParameter("id")
                val aid = parameters.optionalQueryIdentifier("aid") ?: parameters.optionalQueryIdentifier("approvalId")
                DeepLink.Session(identifier(raw, "id", allowsSlash = false), aid)
            }
            "new" -> {
                if (segments.isNotEmpty()) throw DeepLinkError.UnsupportedForm(rawPath)
                DeepLink.New(
                    workspace = parameters.optionalIdentifier("workspace"),
                    preset = parameters.optionalIdentifier("preset"),
                )
            }
            "answer" -> {
                if (segments.isNotEmpty()) throw DeepLinkError.UnsupportedForm(rawPath)
                val session = identifier(parameters.required("session"), "session", allowsSlash = false)
                val key = identifier(parameters.required("key"), "key", allowsSlash = true)
                val separator = key.indexOf('/')
                if (separator < 0 || key.substring(0, separator) != session) {
                    throw DeepLinkError.MismatchedKey(session, key)
                }
                DeepLink.Answer(session, key)
            }
            "send" -> {
                if (segments.isNotEmpty()) throw DeepLinkError.UnsupportedForm(rawPath)
                DeepLink.Send(identifier(parameters.required("draft"), "draft", allowsSlash = false))
            }
            "running" -> {
                if (segments.isNotEmpty()) throw DeepLinkError.UnsupportedForm(rawPath)
                DeepLink.Running(parameters.optionalIdentifier("focus"))
            }
            else -> throw DeepLinkError.UnknownRoute(host)
        }
    }

    fun parseOrNull(text: String): DeepLink? = runCatching { parse(text) }.getOrNull()

    private fun validScheme(scheme: String): Boolean {
        if (scheme.isEmpty() || !scheme[0].isLetter() || !scheme[0].isASCII()) return false
        for (i in 1 until scheme.length) {
            val c = scheme[i]
            if (!(c.isLetterOrDigit() && c.isASCII()) && c != '+' && c != '-' && c != '.') return false
        }
        return true
    }

    private fun Char.isASCII(): Boolean = code < 128

    private fun parseQuery(rawQuery: String?): Map<String, List<String>> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val collected = LinkedHashMap<String, MutableList<String>>()
        for (item in rawQuery.split('&')) {
            if (item.isEmpty()) continue
            val eq = item.indexOf('=')
            val name = percentDecode(if (eq >= 0) item.substring(0, eq) else item)
            val value = if (eq >= 0) percentDecode(item.substring(eq + 1)) else ""
            collected.getOrPut(name.lowercase()) { ArrayList() }.add(value)
        }
        return collected
    }

    private fun identifier(raw: String, field: String, allowsSlash: Boolean): String {
        if (raw.isEmpty()) throw DeepLinkError.MissingParameter(field)
        if (raw.codePointCount(0, raw.length) > DeepLink.MAXIMUM_IDENTIFIER_LENGTH) {
            throw DeepLinkError.InvalidParameter(field, raw)
        }
        var offset = 0
        while (offset < raw.length) {
            val cp = raw.codePointAt(offset)
            val type = Character.getType(cp)
            val isControl = type == Character.CONTROL.toInt()
            val isWhitespace = Character.isWhitespace(cp) || Character.isSpaceChar(cp)
            if (isControl || isWhitespace || (cp == '/'.code && !allowsSlash)) {
                throw DeepLinkError.InvalidParameter(field, raw)
            }
            offset += Character.charCount(cp)
        }
        return raw
    }

    private fun percentDecode(raw: String): String {
        if (!raw.contains('%')) return raw
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%') {
                if (i + 2 >= raw.length) throw DeepLinkError.MalformedUrl(raw)
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi < 0 || lo < 0) throw DeepLinkError.MalformedUrl(raw)
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val cp = raw.codePointAt(i)
                val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                out.write(bytes, 0, bytes.size)
                i += Character.charCount(cp)
            }
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray())).toString()
        } catch (e: CharacterCodingException) {
            throw DeepLinkError.MalformedUrl(raw)
        }
    }

    private class Parameters(private val values: Map<String, List<String>>) {
        @Throws(DeepLinkError::class)
        fun required(name: String): String = optional(name) ?: throw DeepLinkError.MissingParameter(name)

        @Throws(DeepLinkError::class)
        fun optionalIdentifier(name: String): String? {
            val value = optional(name) ?: return null
            if (value.isEmpty()) return null
            return identifier(value, name, allowsSlash = false)
        }

        fun optionalQueryIdentifier(name: String): String? {
            val value = optional(name) ?: return null
            if (value.isEmpty()) return null
            return identifier(value, name, allowsSlash = true)
        }

        @Throws(DeepLinkError.DuplicateParameter::class)
        private fun optional(name: String): String? {
            val all = values[name] ?: return null
            if (all.size != 1) throw DeepLinkError.DuplicateParameter(name)
            return all[0]
        }
    }
}
