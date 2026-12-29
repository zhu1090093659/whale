package dev.dsh.whale.platform

import android.content.Context

/** No Firebase dependency or device token in the standalone build. */
internal object FcmBackend {
    fun initialState(context: Context) = FcmAvailability.NOT_CONFIGURED
    fun requestToken(callback: (String?) -> Unit) = callback(null)
}
