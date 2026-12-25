package dev.dsh.whale.ui.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.BuildConfig
import dev.dsh.whale.R
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.GroupLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.theme.WhaleTheme
import dev.dsh.whale.update.AppRelease
import dev.dsh.whale.update.GitHubReleaseSource
import dev.dsh.whale.update.InstallFailureKind
import dev.dsh.whale.update.MAX_AGGREGATED_NOTE_RELEASES
import dev.dsh.whale.update.UpdateCheckStatus
import dev.dsh.whale.update.UpdateController
import dev.dsh.whale.update.UpdateDownloadState
import dev.dsh.whale.update.UpdateUiState
import dev.dsh.whale.update.formatByteSize
import dev.dsh.whale.update.shortReleaseDate

/** Full update sheet: aggregated release notes across every skipped version, download progress, and one-tap install. */
@Composable
internal fun UpdateSheet(
    controller: UpdateController,
    state: UpdateUiState,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = WhaleTheme.colors
    val offer = state.offer
    WhaleSheet(onDismissRequest = { controller.dismissDialog() }, modifier = modifier) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 2.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.update_ui_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(R.string.update_ui_current_version_line, state.currentVersionName, state.currentVersionCode),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textMuted,
                    )
                }
                IconAction(WhaleIcons.Close, stringResource(R.string.update_ui_close), { controller.dismissDialog() }, tint = colors.textMuted)
            }
            HorizontalDivider(thickness = 0.75.dp, color = colors.hairline)

            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (offer != null) {
                        if (offerIsCachedOrFailed(state)) {
                            NoticeBanner(
                                text = stringResource(R.string.update_ui_showing_cached),
                                tone = NoticeTone.Warning,
                                actionLabel = stringResource(R.string.update_ui_check_again),
                                onAction = { controller.checkManually() },
                            )
                        }
                        SectionCard {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                IconTile(WhaleIcons.Download, hue = colors.accent, size = 46.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        stringResource(R.string.update_ui_new_version_title, offer.latest.version.name),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val meta = buildList {
                                        offer.latest.version.build?.let { add(stringResource(R.string.update_ui_build_tag, it)) }
                                        if (offer.latest.apk.sizeBytes > 0L) add(formatByteSize(offer.latest.apk.sizeBytes))
                                    }.joinToString(" · ")
                                    if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                }
                                val ready = state.download as? UpdateDownloadState.Ready
                                if (ready != null && ready.forTag == offer.latest.tag) {
                                    StatusPill(stringResource(R.string.update_ui_status_ready), colors.success)
                                } else {
                                    StatusPill(stringResource(R.string.update_ui_status_available), colors.accent)
                                }
                            }
                        }

                        Text(
                            text = if (offer.releases.size <= 1) {
                                stringResource(R.string.update_ui_aggregate_summary_single)
                            } else {
                                stringResource(R.string.update_ui_aggregate_summary_multi, offer.releases.size)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted,
                        )

                        if (BuildConfig.BUILD_TYPE == "debug") {
                            NoticeBanner(
                                text = stringResource(R.string.update_ui_debug_signature_text),
                                title = stringResource(R.string.update_ui_debug_signature_title),
                                tone = NoticeTone.Warning,
                            )
                        }

                        if (state.permissionHint) {
                            NoticeBanner(
                                text = stringResource(R.string.update_ui_permission_text),
                                title = stringResource(R.string.update_ui_permission_title),
                                tone = NoticeTone.Warning,
                                actionLabel = stringResource(R.string.update_ui_permission_action),
                                onAction = { controller.openInstallPermissionSettings() },
                            )
                        }

                        val download = state.download
                        if (download is UpdateDownloadState.Running) {
                            DownloadProgressCard(download)
                        }
                        if (download is UpdateDownloadState.Failed) {
                            NoticeBanner(
                                text = downloadFailureText(download),
                                title = stringResource(R.string.update_ui_download_failed_title),
                                tone = NoticeTone.Error,
                            )
                        }

                        GroupLabel(stringResource(R.string.update_ui_release_notes_section))
                        val shown = offer.releases.take(MAX_AGGREGATED_NOTE_RELEASES)
                        for (release in shown) ReleaseNoteCard(release)
                        if (offer.releases.size > shown.size) {
                            Text(
                                stringResource(R.string.update_ui_more_versions_hint, offer.releases.size - shown.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textFaint,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            QuietButton(onClick = { onOpenUrl(offer.latest.htmlUrl) }) {
                                Text(stringResource(R.string.update_ui_open_github))
                            }
                        }
                    } else {
                        when {
                            state.checking -> SectionCard {
                                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = colors.accent)
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(stringResource(R.string.update_ui_checking), style = MaterialTheme.typography.titleSmall)
                                        Text(stringResource(R.string.update_ui_checking_detail), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                    }
                                }
                            }
                            state.checkStatus == UpdateCheckStatus.UP_TO_DATE -> {
                                EmptyState(
                                    title = stringResource(R.string.update_ui_up_to_date_title),
                                    detail = stringResource(R.string.update_ui_up_to_date_detail, state.currentVersionName),
                                    icon = WhaleIcons.Check,
                                )
                                state.latestRelease?.let { latest ->
                                    GroupLabel(stringResource(R.string.update_ui_latest_notes_section))
                                    ReleaseNoteCard(latest)
                                }
                            }
                            state.checkStatus == UpdateCheckStatus.UNAVAILABLE -> {
                                NoticeBanner(
                                    text = stringResource(R.string.update_ui_unavailable_detail) + (state.checkErrorDetail?.let { "\n$it" } ?: ""),
                                    title = stringResource(R.string.update_ui_unavailable_title),
                                    tone = NoticeTone.Error,
                                )
                                SectionCard {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                                        QuietButton(onClick = { onOpenUrl(GitHubReleaseSource.RELEASES_PAGE) }) {
                                            Text(stringResource(R.string.update_ui_open_github))
                                        }
                                    }
                                }
                            }
                            else -> SectionCard {
                                Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.Center) {
                                    QuietButton(onClick = { controller.checkManually() }) { Text(stringResource(R.string.update_ui_check_now)) }
                                }
                            }
                        }
                    }
                }
            }

            // Fixed footer stays reachable without scrolling through release notes or with the keyboard open.
            Column(
                Modifier.fillMaxWidth().background(colors.canvas).navigationBarsPadding().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HorizontalDivider(thickness = 0.75.dp, color = colors.hairline, modifier = Modifier.padding(bottom = 10.dp))
                when (val download = state.download) {
                    is UpdateDownloadState.Running -> Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PrimaryButton(onClick = {}, enabled = false, modifier = Modifier.weight(1f)) {
                            ButtonLabel(text = stringResource(R.string.update_ui_downloading), busy = true)
                        }
                        QuietButton(onClick = { controller.cancelDownload() }) { Text(stringResource(R.string.update_ui_cancel)) }
                    }
                    is UpdateDownloadState.Ready -> PrimaryButton(
                        onClick = { controller.installReady() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        ButtonLabel(
                            text = stringResource(if (state.permissionHint) R.string.update_ui_grant_and_install else R.string.update_ui_install_now),
                            icon = WhaleIcons.Download,
                        )
                    }
                    else -> PrimaryButton(
                        onClick = {
                            if (offer != null) controller.startDownloadAndInstall() else controller.checkManually()
                        },
                        enabled = offer != null || !state.checking,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        when {
                            offer != null -> ButtonLabel(
                                text = stringResource(if (download is UpdateDownloadState.Failed) R.string.update_ui_retry_download else R.string.update_ui_download_and_install),
                                icon = WhaleIcons.Download,
                            )
                            state.checking -> ButtonLabel(text = stringResource(R.string.update_ui_checking), busy = true)
                            else -> ButtonLabel(text = stringResource(R.string.update_ui_check_now), icon = WhaleIcons.Refresh)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    QuietButton(onClick = { controller.checkManually() }, enabled = !state.checking) {
                        Text(stringResource(R.string.update_ui_check_again))
                    }
                    QuietButton(onClick = { onOpenUrl(offer?.latest?.htmlUrl ?: GitHubReleaseSource.RELEASES_PAGE) }) {
                        Text(stringResource(R.string.update_ui_open_github))
                    }
                }
            }
        }
    }
}

private fun offerIsCachedOrFailed(state: UpdateUiState): Boolean = state.checkStatus == UpdateCheckStatus.UNAVAILABLE

@Composable
private fun DownloadProgressCard(download: UpdateDownloadState.Running) {
    val colors = WhaleTheme.colors
    SectionCard {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.update_ui_downloading), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            val total = download.totalBytes?.takeIf { it > 0L }
            if (total != null) {
                val pct = ((download.receivedBytes.coerceIn(0L, total) * 100L) / total).toInt().coerceIn(0, 100)
                LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.update_ui_download_progress, formatByteSize(download.receivedBytes), formatByteSize(total), pct),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textMuted,
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.update_ui_download_progress_unknown, formatByteSize(download.receivedBytes)),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textMuted,
                )
            }
        }
    }
}

@Composable
private fun downloadFailureText(failed: UpdateDownloadState.Failed): String = when (failed.kind) {
    InstallFailureKind.CHECKSUM_MISSING -> stringResource(R.string.update_ui_err_checksum_missing)
    InstallFailureKind.CHECKSUM_MISMATCH -> stringResource(R.string.update_ui_err_checksum_mismatch)
    InstallFailureKind.SIGNATURE_MISMATCH -> stringResource(R.string.update_ui_err_signature)
    InstallFailureKind.PACKAGE_MISMATCH -> stringResource(R.string.update_ui_err_package)
    InstallFailureKind.DOWNGRADE -> stringResource(R.string.update_ui_err_downgrade)
    InstallFailureKind.INSTALLER_UNAVAILABLE -> stringResource(R.string.update_ui_err_installer)
    InstallFailureKind.NETWORK -> failed.detail?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.update_ui_err_network_detail, it) }
        ?: stringResource(R.string.update_ui_err_network_generic)
    InstallFailureKind.UNKNOWN -> failed.detail?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.update_ui_err_unknown_detail, it) }
        ?: stringResource(R.string.update_ui_err_unknown_generic)
}

@Composable
private fun ReleaseNoteCard(release: AppRelease) {
    val colors = WhaleTheme.colors
    SectionCard {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    release.version.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                release.version.build?.let { MetaTag(stringResource(R.string.update_ui_build_tag, it)) }
            }
            shortReleaseDate(release.publishedAt)?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = colors.textFaint)
            }
            val notes = release.cleanedNotes
            if (notes.isNotBlank()) {
                MarkdownText(markdown = notes, modifier = Modifier.fillMaxWidth())
            } else {
                Text(stringResource(R.string.update_ui_empty_release_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
        }
    }
}
