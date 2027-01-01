package club.touchtech.openmemeband.ui.bandsettings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.features.FileJob
import club.touchtech.openmemeband.features.tube.BandTubeFeature
import club.touchtech.openmemeband.features.tube.TubeQuality
import club.touchtech.openmemeband.ui.band.CollectBandMessages
import club.touchtech.openmemeband.ui.band.ConfirmDialog
import club.touchtech.openmemeband.ui.band.FacesAppsViewModel
import club.touchtech.openmemeband.ui.band.JobCard
import club.touchtech.openmemeband.ui.components.IconTile
import club.touchtech.openmemeband.ui.components.ListRow
import club.touchtech.openmemeband.ui.components.PillButton
import club.touchtech.openmemeband.ui.components.PillStyle
import club.touchtech.openmemeband.ui.components.PushedScreen
import club.touchtech.openmemeband.ui.components.RowGroup
import club.touchtech.openmemeband.ui.components.SectionTitle
import club.touchtech.openmemeband.ui.components.SwitchListRow
import club.touchtech.openmemeband.ui.features.FeaturesViewModel
import club.touchtech.openmemeband.ui.nav.Route
import club.touchtech.openmemeband.ui.nav.nav
import club.touchtech.openmemeband.ui.theme.Omb

private enum class TubeState { STREAMING, CONNECTED, READY, MISSING }

@Composable
fun BandTubeScreen() {
    val vm: FeaturesViewModel = viewModel()
    val files: FacesAppsViewModel = viewModel()
    val status by vm.bandTube.collectAsStateWithLifecycle()
    val apps by vm.bandApps.collectAsStateWithLifecycle()
    val bundled by files.bundledTube.collectAsStateWithLifecycle()
    val job by files.job.collectAsStateWithLifecycle()
    val jobFrom by files.jobFrom.collectAsStateWithLifecycle()
    val fileName by files.fileName.collectAsStateWithLifecycle()
    val navigator = nav
    var confirmRemove by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    CollectBandMessages(files.messages)

    val app = apps?.firstOrNull { it.packageName == BandTubeFeature.PACKAGE }
    val installed = app != null
    val working = job is FileJob.Working
    val state = when {
        !installed -> TubeState.MISSING
        status.streaming -> TubeState.STREAMING
        status.bandConnected -> TubeState.CONNECTED
        else -> TubeState.READY
    }
    val shipped = bundled
    val version = app?.versionCode
    val subtitle = when {
        !installed -> stringResource(R.string.bandsettings_nav_app_sub_missing)
        version != null && shipped != null && shipped.manifest.versionCode == version ->
            stringResource(R.string.bandsettings_nav_app_sub, shipped.manifest.versionName)
        version != null -> stringResource(R.string.bandsettings_nav_app_sub_build, version)
        else -> null
    }

    PushedScreen(stringResource(R.string.bt_title), onBack = { navigator.back() }, subtitle = subtitle) {
        if (job != FileJob.Idle && jobFrom == Route.BandTube) {
            item(key = "job") { JobCard(job, fileName, files::clearResult) }
        }
        item {
            TubeHeroCard(
                state = state,
                nowPlaying = status.nowPlaying,
                canInstall = shipped != null,
                busy = working,
                onAction = {
                    if (state == TubeState.MISSING) {
                        files.installBundled(shipped, Route.BandTube)
                    } else {
                        vm.openBandTube()
                    }
                },
            )
        }
        item {
            val c = Omb.colors
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.bt_quality_title), style = Omb.text.rowTitle, color = c.text)
                Text(stringResource(R.string.bt_quality_sub), style = Omb.text.rowSub, color = c.textSecondary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TubeQuality.entries.forEach { q ->
                        val selected = status.quality == q
                        PillButton(
                            text = q.label,
                            onClick = { vm.setBandTubeQuality(q) },
                            modifier = Modifier.weight(1f),
                            style = if (selected) PillStyle.FILLED else PillStyle.OUTLINED,
                            content = if (selected) c.onPrimary else c.primary,
                        )
                    }
                }
            }
        }
        item {
            RowGroup {
                row {
                    SwitchListRow(
                        title = stringResource(R.string.bt_mute),
                        subtitle = stringResource(R.string.bt_mute_sub),
                        checked = status.muted,
                    ) { vm.toggleBandTubeMute() }
                }
                row {
                    ListRow(
                        title = stringResource(R.string.bt_refresh_feed),
                        subtitle = stringResource(R.string.bt_refresh_feed_sub),
                        leading = { IconTile(R.drawable.ic_sync) },
                        onClick = { vm.refreshBandTubeFeed() },
                    )
                }
                if (status.streaming) {
                    row {
                        ListRow(
                            title = stringResource(R.string.bt_stop_stream),
                            subtitle = stringResource(R.string.bt_stop_stream_sub),
                            leading = { IconTile(R.drawable.ic_pause, container = Omb.colors.roseContainer, content = Omb.colors.onRoseContainer) },
                            onClick = { vm.stopBandTubeStream() },
                        )
                    }
                }
            }
        }
        item {
            val c = Omb.colors
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.bt_search_title), style = Omb.text.rowTitle, color = c.text)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.bt_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    PillButton(
                        text = stringResource(R.string.bt_search_send),
                        onClick = {
                            if (searchQuery.isNotBlank()) {
                                vm.searchBandTube(searchQuery)
                                searchQuery = ""
                            }
                        },
                        enabled = searchQuery.isNotBlank(),
                        icon = R.drawable.ic_send,
                    )
                }
            }
        }
        item {
            val c = Omb.colors
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.bt_logs_title), style = Omb.text.rowTitle, color = c.text)
                Text(status.statsLine, style = Omb.text.rowSub, color = c.primary)
                val logText = if (status.logs.isEmpty()) "No activity yet. Open BandTube on your band." else status.logs.takeLast(12).joinToString("\n")
                Text(
                    text = logText,
                    style = Omb.text.meta.copy(fontFamily = FontFamily.Monospace, lineHeight = 16.sp),
                    color = c.textSecondary,
                )
            }
        }
        if (app != null) {
            item { SectionTitle(stringResource(R.string.bandsettings_nav_app)) }
            item {
                BandAppManageGroup(
                    app = app,
                    bundled = shipped,
                    icon = R.drawable.ic_play_arrow,
                    enabled = !working,
                    onUpdate = { files.installBundled(shipped, Route.BandTube) },
                    onRemove = { confirmRemove = true },
                )
            }
        }
    }

    if (confirmRemove && app != null) {
        ConfirmDialog(
            question = stringResource(R.string.bt_remove_q),
            confirm = stringResource(R.string.fa_remove),
            onConfirm = {
                confirmRemove = false
                files.uninstallApp(app, Route.BandTube)
            },
            onDismiss = { confirmRemove = false },
        )
    }
}

@Composable
private fun TubeHeroCard(
    state: TubeState,
    nowPlaying: String,
    canInstall: Boolean,
    busy: Boolean,
    onAction: () -> Unit,
) {
    val c = Omb.colors
    val ok = state != TubeState.MISSING
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(c.roseContainer).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.height(26.dp).clip(CircleShape).background(c.surface).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(painterResource(if (ok) R.drawable.ic_check_circle else R.drawable.ic_error), null, Modifier.size(14.dp), tint = c.onRoseContainer)
            Text(
                stringResource(
                    when (state) {
                        TubeState.STREAMING -> R.string.bt_status_streaming
                        TubeState.CONNECTED -> R.string.bt_status_connected
                        TubeState.READY -> R.string.bt_status_ready
                        TubeState.MISSING -> R.string.bt_status_missing
                    },
                ),
                style = Omb.text.meta.copy(fontWeight = Omb.text.chip.fontWeight),
                color = c.onRoseContainer,
            )
        }
        Text(
            if (state == TubeState.STREAMING && nowPlaying.isNotBlank()) nowPlaying else stringResource(R.string.bt_hero),
            style = Omb.text.cardTitle.copy(fontSize = 20.sp, lineHeight = 25.sp),
            color = c.onRoseContainer,
        )
        Text(
            stringResource(
                when (state) {
                    TubeState.STREAMING -> R.string.bt_body_streaming
                    TubeState.CONNECTED -> R.string.bt_body_connected
                    TubeState.READY -> R.string.bt_body_ready
                    TubeState.MISSING -> if (canInstall) R.string.bt_body_missing else R.string.bt_body_missing_no_file
                },
            ),
            style = Omb.text.rowSub.copy(lineHeight = 19.sp),
            color = c.onRoseContainer,
        )
        if (state == TubeState.MISSING) {
            if (canInstall) {
                PillButton(
                    stringResource(R.string.bandsettings_nav_install),
                    onAction,
                    enabled = !busy,
                    icon = R.drawable.ic_upload_file,
                    container = c.onRoseContainer,
                    content = c.roseContainer,
                )
            }
        } else {
            PillButton(
                stringResource(R.string.bt_open_on_band),
                onAction,
                icon = R.drawable.ic_open_in_new,
                container = c.onRoseContainer,
                content = c.roseContainer,
            )
        }
    }
}
