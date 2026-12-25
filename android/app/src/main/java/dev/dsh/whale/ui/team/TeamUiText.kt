package dev.dsh.whale.ui.team

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.dsh.whale.R
import dev.dsh.whale.account.ServiceAddressException
import dev.dsh.whale.team.HubSignInService
import dev.dsh.whale.team.TeamAssigneeType
import dev.dsh.whale.team.TeamHubAccountSignInException
import dev.dsh.whale.team.TeamHubErrorCode
import dev.dsh.whale.team.TeamHubException
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import dev.dsh.whale.team.TeamQuestionStatus
import dev.dsh.whale.team.TeamStrings

private fun teamRefusedMessage(code: TeamHubErrorCode): String =
    TeamHubException.Refused(status = 400, code = code).userMessage

/**
 * Display-time localization for TeamStrings / hub refusal / sign-in copy. TeamStrings and
 * TeamUiLogic stay untouched for domain and unit tests; Compose surfaces localize matching copy.
 */
private val teamDomainTextResources: Map<String, Int> = mapOf(
    TeamStrings.MISSING_SESSION to R.string.team_ui_err_missing_session,
    TeamStrings.UNAUTHORIZED to R.string.team_ui_err_unauthorized,
    TeamStrings.NOT_CONFIGURED to R.string.team_ui_err_not_configured,
    TeamStrings.GENERIC to R.string.team_ui_err_generic,
    TeamStrings.TRANSPORT to R.string.team_ui_err_transport,
    TeamStrings.TLS to R.string.team_ui_err_tls,
    TeamStrings.MALFORMED to R.string.team_ui_err_malformed,
    TeamStrings.REWORK_REQUIRED to R.string.team_ui_err_rework_required,
    TeamStrings.WRITE_COMMENT to R.string.team_ui_err_write_comment,
    TeamStrings.CHOOSE_ANSWER to R.string.team_ui_err_choose_answer,
    TeamStrings.EMPTY_ASSERTION to R.string.team_ui_err_empty_assertion,
    TeamStrings.UNBOUND_NOTICE to R.string.team_ui_unbound_notice,

    teamRefusedMessage(TeamHubErrorCode.FORBIDDEN) to R.string.team_ui_err_forbidden,
    teamRefusedMessage(TeamHubErrorCode.NOT_FOUND) to R.string.team_ui_err_not_found,
    teamRefusedMessage(TeamHubErrorCode.CONFLICT) to R.string.team_ui_err_conflict,
    teamRefusedMessage(TeamHubErrorCode.VALIDATION_FAILED) to R.string.team_ui_err_validation_failed,
    teamRefusedMessage(TeamHubErrorCode.UNSUPPORTED_PROTOCOL_VERSION) to R.string.team_ui_err_protocol_version,
    teamRefusedMessage(TeamHubErrorCode.INVALID_STATE_TRANSITION) to R.string.team_ui_err_invalid_transition,
    teamRefusedMessage(TeamHubErrorCode.LEASE_EXPIRED) to R.string.team_ui_err_lease_expired,
    teamRefusedMessage(TeamHubErrorCode.LEASE_HELD_BY_OTHER) to R.string.team_ui_err_lease_held,
    teamRefusedMessage(TeamHubErrorCode.HOST_OFFLINE) to R.string.team_ui_err_host_offline,
    teamRefusedMessage(TeamHubErrorCode.QUESTION_ALREADY_ANSWERED) to R.string.team_ui_err_question_answered,
    teamRefusedMessage(TeamHubErrorCode.QUESTION_NOT_PENDING) to R.string.team_ui_err_question_not_pending,
    teamRefusedMessage(TeamHubErrorCode.HOST_MISMATCH) to R.string.team_ui_err_host_mismatch,
    teamRefusedMessage(TeamHubErrorCode.PAYLOAD_TOO_LARGE) to R.string.team_ui_err_payload_too_large,
    teamRefusedMessage(TeamHubErrorCode.RATE_LIMITED) to R.string.team_ui_err_rate_limited,
    teamRefusedMessage(TeamHubErrorCode.INTERNAL_ERROR) to R.string.team_ui_err_internal,
    teamRefusedMessage(TeamHubErrorCode.INVALID_PKCE) to R.string.team_ui_err_invalid_pkce,
    teamRefusedMessage(TeamHubErrorCode.INVALID_OAUTH_CODE) to R.string.team_ui_err_invalid_oauth_code,
    teamRefusedMessage(TeamHubErrorCode.INVALID_REFRESH_TOKEN) to R.string.team_ui_err_invalid_refresh_token,
    teamRefusedMessage(TeamHubErrorCode.ISSUE_NOT_FOUND) to R.string.team_ui_err_issue_not_found,
    teamRefusedMessage(TeamHubErrorCode.HOST_NOT_FOUND) to R.string.team_ui_err_host_not_registered,
    teamRefusedMessage(TeamHubErrorCode.MEMBER_NOT_FOUND) to R.string.team_ui_err_member_not_found,
    teamRefusedMessage(TeamHubErrorCode.USER_NOT_FOUND) to R.string.team_ui_err_user_not_found,
    teamRefusedMessage(TeamHubErrorCode.ALREADY_MEMBER) to R.string.team_ui_err_already_member,
    teamRefusedMessage(TeamHubErrorCode.NOT_CONFIGURED) to R.string.team_ui_err_hub_not_configured,
    teamRefusedMessage(TeamHubErrorCode.NOT_LINKED) to R.string.team_ui_err_not_linked,
    teamRefusedMessage(TeamHubErrorCode.ACCOUNT_UNAVAILABLE) to R.string.team_ui_err_account_unavailable,

    TeamHubAccountSignInException.AccountSignedOut.userMessage to R.string.team_ui_signin_account_signed_out,
    TeamHubAccountSignInException.AccountSessionEnded.userMessage to R.string.team_ui_signin_account_session_ended,
    TeamHubAccountSignInException.AccountSuspended.userMessage to R.string.team_ui_signin_account_suspended,
    TeamHubAccountSignInException.AccountServiceNotReady.userMessage to R.string.team_ui_signin_account_not_ready,
    TeamHubAccountSignInException.AccountServiceRefused(0).userMessage to R.string.team_ui_signin_account_refused,
    TeamHubAccountSignInException.MembershipInactive.userMessage to R.string.team_ui_signin_membership_inactive,
    TeamHubAccountSignInException.AssertionRejected.userMessage to R.string.team_ui_signin_assertion_rejected,
    TeamHubAccountSignInException.Unreachable(HubSignInService.ACCOUNT_SERVICE, "").userMessage to R.string.team_ui_signin_unreachable_account,
    TeamHubAccountSignInException.Unreachable(HubSignInService.TEAM_HUB, "").userMessage to R.string.team_ui_signin_unreachable_hub,

    ServiceAddressException.Empty.userMessage to R.string.account_ui_addr_err_empty,
    ServiceAddressException.Malformed.userMessage to R.string.account_ui_addr_err_malformed,
    ServiceAddressException.MissingScheme.userMessage to R.string.account_ui_addr_err_missing_scheme,
    ServiceAddressException.CredentialsNotAllowed.userMessage to R.string.account_ui_addr_err_no_credentials,
    ServiceAddressException.MissingHost.userMessage to R.string.account_ui_addr_err_missing_host,
    ServiceAddressException.QueryNotAllowed.userMessage to R.string.account_ui_addr_err_no_query,
    ServiceAddressException.FragmentNotAllowed.userMessage to R.string.account_ui_addr_err_no_fragment,
    "The team request failed. Try again." to R.string.team_ui_err_request_failed_fallback,
    "The sign-in callback link could not be read." to R.string.team_ui_err_callback_unreadable,
    "Hub redirect URI is invalid." to R.string.team_ui_err_hub_redirect_invalid,
    "The hub did not return an authorization code." to R.string.team_ui_err_no_auth_code,
)

@Composable
internal fun localizedTeamText(text: String?): String? {
    if (text == null) return null
    val resId = teamDomainTextResources[text] ?: return text
    return stringResource(resId)
}

internal fun localizedTeamText(context: Context, text: String?): String? {
    if (text == null) return null
    val resId = teamDomainTextResources[text] ?: return text
    return context.getString(resId)
}

@Composable
internal fun teamStatusLabelText(kind: TeamIssueStatus?, fallback: String): String = when (kind) {
    TeamIssueStatus.TODO -> stringResource(R.string.team_ui_status_todo)
    TeamIssueStatus.ASSIGNED -> stringResource(R.string.team_ui_status_assigned)
    TeamIssueStatus.WAITING_HOST -> stringResource(R.string.team_ui_status_waiting_host)
    TeamIssueStatus.RUNNING -> stringResource(R.string.team_ui_status_running)
    TeamIssueStatus.IN_REVIEW -> stringResource(R.string.team_ui_status_in_review)
    TeamIssueStatus.DONE -> stringResource(R.string.team_ui_status_done)
    TeamIssueStatus.CANCELED -> stringResource(R.string.team_ui_status_canceled)
    TeamIssueStatus.FAILED -> stringResource(R.string.team_ui_status_failed)
    null -> fallback
}

@Composable
internal fun teamQuestionStatusLabelText(kind: TeamQuestionStatus?, fallback: String): String = when (kind) {
    TeamQuestionStatus.PENDING -> stringResource(R.string.team_ui_question_status_pending)
    TeamQuestionStatus.ANSWERED -> stringResource(R.string.team_ui_question_status_answered)
    TeamQuestionStatus.DISMISSED -> stringResource(R.string.team_ui_question_status_dismissed)
    TeamQuestionStatus.EXPIRED -> stringResource(R.string.team_ui_question_status_expired)
    null -> fallback
}

internal fun teamAssigneeDisplay(
    issue: TeamIssue,
    member: (String) -> String?,
    agent: (String) -> String?,
    unassigned: String,
    unknownAgent: String,
): String = when (issue.assigneeType) {
    TeamAssigneeType.MEMBER -> issue.assigneeMemberId?.let(member) ?: unassigned
    TeamAssigneeType.AGENT -> issue.assigneeAgentId?.let { agent(it) ?: unknownAgent } ?: unassigned
    null -> unassigned
}
