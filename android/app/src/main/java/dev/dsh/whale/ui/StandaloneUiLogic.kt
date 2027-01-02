package dev.dsh.whale.ui

import dev.dsh.whale.R
import dev.dsh.whale.core.ActiveRoute
import dev.dsh.whale.core.StandaloneErrorCode

/** Pure mapping helpers from protocol §46 error/transport states to localized string resources. */
internal object StandaloneUiLogic {

    fun errorStringRes(code: StandaloneErrorCode): Int = when (code) {
        StandaloneErrorCode.INVALID_ORIGIN -> R.string.standalone_err_invalid_origin
        StandaloneErrorCode.INVALID_ORIGIN_OFFICIAL -> R.string.standalone_err_official_origin
        StandaloneErrorCode.QR_INVALID -> R.string.standalone_err_qr_invalid
        StandaloneErrorCode.QR_VERSION_UNSUPPORTED -> R.string.standalone_err_qr_version
        StandaloneErrorCode.QR_ROUTE_MISSING -> R.string.standalone_err_qr_route_missing
        StandaloneErrorCode.QR_ROUTE_ORPHAN -> R.string.standalone_err_qr_route_orphan
        StandaloneErrorCode.QR_DUPLICATE_FIELD -> R.string.standalone_err_qr_duplicate
        StandaloneErrorCode.QR_QUERY_FORBIDDEN -> R.string.standalone_err_qr_query
        StandaloneErrorCode.QR_FIELD_INVALID -> R.string.standalone_err_qr_field
        StandaloneErrorCode.PIN_NOT_ALLOWED -> R.string.standalone_err_pin_not_allowed
        StandaloneErrorCode.INVALID_PIN -> R.string.standalone_err_invalid_pin
        StandaloneErrorCode.BINDING_INCOMPLETE -> R.string.standalone_err_binding_incomplete
        StandaloneErrorCode.BINDING_UNSUPPORTED -> R.string.standalone_err_binding_unsupported
        StandaloneErrorCode.IDENTITY_CONFLICT -> R.string.standalone_err_identity_conflict
        StandaloneErrorCode.ROUTE_REQUIRED -> R.string.standalone_err_route_required
        StandaloneErrorCode.INVALID_PARAMS -> R.string.standalone_err_invalid_params
        StandaloneErrorCode.AUTH_FAILED,
        StandaloneErrorCode.INVITE_INVALID,
        StandaloneErrorCode.LEASE_STALE,
        -> R.string.standalone_err_auth

        StandaloneErrorCode.UNKNOWN_ROUTE -> R.string.standalone_err_unknown_route
        StandaloneErrorCode.UNKNOWN_ID -> R.string.standalone_err_unknown_id
        StandaloneErrorCode.CAPACITY,
        StandaloneErrorCode.INSTANCE_MISMATCH,
        -> R.string.standalone_err_capacity

        StandaloneErrorCode.ORIGIN_MISMATCH -> R.string.standalone_err_origin_mismatch
        StandaloneErrorCode.RATE_LIMITED -> R.string.standalone_err_rate_limited
        StandaloneErrorCode.CONNECTOR_OFFLINE -> R.string.standalone_err_connector_offline
        StandaloneErrorCode.REDIRECT_FORBIDDEN -> R.string.standalone_err_redirect
        StandaloneErrorCode.TLS_PIN_MISMATCH -> R.string.standalone_err_tls_pin
        StandaloneErrorCode.TLS_UNTRUSTED -> R.string.standalone_err_tls_untrusted
        StandaloneErrorCode.PIN_UNSUPPORTED -> R.string.standalone_err_pin_unsupported
        StandaloneErrorCode.RELAY_UNREACHABLE -> R.string.standalone_err_unreachable
    }

    /** Current transport label: UDP direct / LAN / Self-hosted WSS for standalone, preserving legacy labels. */
    fun transportLabelRes(route: ActiveRoute?, standalone: Boolean): Int {
        val active = route ?: return R.string.standalone_transport_unconnected
        return when {
            active.carrier == "quic" -> R.string.connection_route_quic
            active.carrier == "webrtc" -> R.string.connection_route_webrtc
            active.carrier == "udp" -> R.string.connection_route_udp
            active.carrier == "tcp" -> R.string.connection_route_tcp
            active.carrier == "region" -> R.string.connection_route_edge
            active.tier == 0 -> R.string.connection_route_lan
            active.tier == 1 -> R.string.connection_route_direct
            standalone || active.relayProvider == "standalone-v1" -> R.string.standalone_route_wss
            else -> R.string.connection_route_relay
        }
    }
}