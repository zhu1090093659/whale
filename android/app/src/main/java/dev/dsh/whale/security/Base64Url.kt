package dev.dsh.whale.security

import android.util.Base64

object Base64Url {
    fun encode(data: ByteArray): String = Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun decode(text: String): ByteArray? {
        if (text.isEmpty()) return null
        return try {
            val data = Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP)
            if (encode(data) == text) data else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
