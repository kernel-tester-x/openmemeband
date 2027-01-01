package club.touchtech.openmemeband.ui.bandsettings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.features.BundledApp
import club.touchtech.openmemeband.features.FileJob
import club.touchtech.openmemeband.features.remote.BandRemoteFeature
import club.touchtech.openmemeband.features.remote.CursorPointer
import club.touchtech.openmemeband.features.remote.RemoteAccessibilityService
import club.touchtech.openmemeband.protocol.features.BandApp
import club.touchtech.openmemeband.ui.alerts.rememberResumeTick
import club.touchtech.openmemeband.ui.band.CollectBandMessages
import club.touchtech.openmemeband.ui.band.ConfirmDialog
import club.touchtech.openmemeband.ui.band.FacesAppsViewModel
import club.touchtech.openmemeband.ui.band.JobCard
import club.touchtech.openmemeband.ui.band.navUpdateAvailable
import club.touchtech.openmemeband.ui.components.IconTile
import club.touchtech.openmemeband.ui.components.ListRow
import club.touchtech.openmemeband.ui.components.PillButton
import club.touchtech.openmemeband.ui.components.PushedScreen
import club.touchtech.openmemeband.ui.components.RowGroup
import club.touchtech.openmemeband.ui.components.SectionTitle
import club.touchtech.openmemeband.ui.components.SwitchListRow
import club.touchtech.openmemeband.ui.features.FeaturesViewModel
import club.touchtech.openmemeband.ui.nav.Route
import club.touchtech.openmemeband.ui.nav.nav
import club.touchtech.openmemeband.ui.theme.Omb

private enum class RemoteState { CONNECTED, READY, NO_A11Y, MISSING }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BandRemoteScreen() {
    val vm: FeaturesViewModel = viewModel()
    val files: FacesAppsViewModel = viewModel()
    val status by vm.bandRemote.collectAsStateWithLifecycle()
    val apps by vm.bandApps.collectAsStateWithLifecycle()
    val bundled by files.bundledRemote.collectAsStateWithLifecycle()
    val job by files.job.collectAsStateWithLifecycle()
    val jobFrom by files.jobFrom.collectAsStateWithLifecycle()
    val fileName by files.fileName.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val navigator = nav
    val resume = rememberResumeTick()
    val a11yOn = remember(resume) { RemoteAccessibilityService.isRunning() }
    val canOverlay = remember(resume) { CursorPointer.canDraw(context) }
    var confirmRemove by remember { mutableStateOf(false) }
    CollectBandMessages(files.messages)

    val app = apps?.firstOrNull { it.packageName == BandRemoteFeature.PACKAGE }
    val installed = app != null
    val working = job is FileJob.Working
    val state = when {
        !installed -> RemoteState.MISSING
        !a11yOn -> RemoteState.NO_A11Y
        status.bandConnected -> RemoteState.CONNECTED
        else -> RemoteState.READY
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

    val openA11y: () -> Unit = {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
    val openOverlay: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    PushedScreen(stringResource(R.string.br_title), onBack = { navigator.back() }, subtitle = subtitle) {
        if (job != FileJob.Idle && jobFrom == Route.BandRemote) {
            item(key = "job") { JobCard(job, fileName, files::clearResult) }
        }
        item {
            RemoteHeroCard(
                state = state,
                canInstall = shipped != null,
                busy = working,
                onAction = {
                    when (state) {
                        RemoteState.MISSING -> files.installBundled(shipped, Route.BandRemote)
                        RemoteState.NO_A11Y -> openA11y()
                        RemoteState.READY, RemoteState.CONNECTED -> vm.openBandRemote()
                    }
                },
            )
        }
        item {
            RowGroup {
                row {
                    ListRow(
                        title = stringResource(R.string.br_a11y_row),
                        subtitle = stringResource(if (a11yOn) R.string.br_a11y_on else R.string.br_a11y_off),
                        leading = {
                            IconTile(
                                R.drawable.ic_accessibility,
                                container = if (a11yOn) Omb.colors.mintContainer else Omb.colors.roseContainer,
                                content = if (a11yOn) Omb.colors.onMintContainer else Omb.colors.onRoseContainer,
                            )
                        },
                        onClick = openA11y,
                    )
                }
                row {
                    ListRow(
                        title = stringResource(R.string.br_overlay_row),
                        subtitle = stringResource(if (canOverlay) R.string.br_overlay_on else R.string.br_overlay_off),
                        leading = { IconTile(R.drawable.ic_tune) },
                        onClick = openOverlay,
                    )
                }
                row {
                    SwitchListRow(
                        title = stringResource(R.string.br_mouse_mode),
                        subtitle = stringResource(R.string.br_mouse_mode_sub),
                        checked = status.mouseMode,
                        enabled = a11yOn && canOverlay,
                    ) { on -> vm.setRemoteMouseMode(on) }
                }
                row {
                    SwitchListRow(
                        title = stringResource(R.string.br_true_drag),
                        subtitle = stringResource(R.string.br_true_drag_sub),
                        checked = status.trueDrag,
                    ) { on -> vm.setRemoteTrueDrag(on) }
                }
            }
        }
        item {
            val c = Omb.colors
            val chips = listOf("Swipes", "Tap", "Drag", "Mouse cursor", "Back / Home", "Volume", "Quick Settings", "Lock")
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.br_activity_title), style = Omb.text.rowTitle, color = c.text)
                Text(
                    stringResource(R.string.br_last_cmd, status.lastCommand, status.commandCount),
                    style = Omb.text.rowSub,
                    color = c.textSecondary,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    chips.forEach { label ->
                        Box(
                            Modifier.height(30.dp).clip(CircleShape).background(c.surface).padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(label, style = Omb.text.rowSub.copy(fontWeight = Omb.text.meta.fontWeight), color = c.text)
                        }
                    }
                }
            }
        }
        if (app != null) {
            item { SectionTitle(stringResource(R.string.bandsettings_nav_app)) }
            item {
                BandAppManageGroup(
                    app = app,
                    bundled = shipped,
                    icon = R.drawable.ic_phone_android,
                    enabled = !working,
                    onUpdate = { files.installBundled(shipped, Route.BandRemote) },
                    onRemove = { confirmRemove = true },
                )
            }
        }
    }

    if (confirmRemove && app != null) {
        ConfirmDialog(
            question = stringResource(R.string.br_remove_q),
            confirm = stringResource(R.string.fa_remove),
            onConfirm = {
                confirmRemove = false
                files.uninstallApp(app, Route.BandRemote)
            },
            onDismiss = { confirmRemove = false },
        )
    }
}

@Composable
private fun RemoteHeroCard(state: RemoteState, canInstall: Boolean, busy: Boolean, onAction: () -> Unit) {
    val c = Omb.colors
    val ok = state == RemoteState.CONNECTED || state == RemoteState.READY
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(c.primaryContainer).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.height(26.dp).clip(CircleShape).background(c.surface).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(painterResource(if (ok) R.drawable.ic_check_circle else R.drawable.ic_error), null, Modifier.size(14.dp), tint = c.onPrimaryContainer)
            Text(
                stringResource(
                    when (state) {
                        RemoteState.CONNECTED -> R.string.br_status_connected
                        RemoteState.READY -> R.string.br_status_ready
                        RemoteState.NO_A11Y -> R.string.br_status_no_a11y
                        RemoteState.MISSING -> R.string.br_status_missing
                    },
                ),
                style = Omb.text.meta.copy(fontWeight = Omb.text.chip.fontWeight),
                color = c.onPrimaryContainer,
            )
        }
        Text(stringResource(R.string.br_hero), style = Omb.text.cardTitle.copy(fontSize = 20.sp, lineHeight = 25.sp), color = c.onPrimaryContainer)
        Text(
            stringResource(
                when (state) {
                    RemoteState.CONNECTED -> R.string.br_body_connected
                    RemoteState.READY -> R.string.br_body_ready
                    RemoteState.NO_A11Y -> R.string.br_body_no_a11y
                    RemoteState.MISSING -> if (canInstall) R.string.br_body_missing else R.string.br_body_missing_no_file
                },
            ),
            style = Omb.text.rowSub.copy(lineHeight = 19.sp),
            color = c.onPrimaryContainer,
        )
        when (state) {
            RemoteState.MISSING -> if (canInstall) {
                PillButton(
                    stringResource(R.string.bandsettings_nav_install),
                    onAction,
                    enabled = !busy,
                    icon = R.drawable.ic_upload_file,
                    container = c.onPrimaryContainer,
                    content = c.primaryContainer,
                )
            }
            RemoteState.NO_A11Y -> PillButton(
                stringResource(R.string.alerts_allow),
                onAction,
                container = c.onPrimaryContainer,
                content = c.primaryContainer,
            )
            RemoteState.READY, RemoteState.CONNECTED -> PillButton(
                stringResource(R.string.br_open_on_band),
                onAction,
                icon = R.drawable.ic_open_in_new,
                container = c.onPrimaryContainer,
                content = c.primaryContainer,
            )
        }
    }
}

@Composable
internal fun BandAppManageGroup(
    app: BandApp,
    bundled: BundledApp?,
    icon: Int,
    enabled: Boolean,
    onUpdate: () -> Unit,
    onRemove: () -> Unit,
) {
    val c = Omb.colors
    val code = app.versionCode
    val update = navUpdateAvailable(app, bundled)
    RowGroup {
        row {
            val value = when {
                code == null -> null
                bundled != null && bundled.manifest.versionCode == code ->
                    stringResource(R.string.bandsettings_nav_version_value, bundled.manifest.versionName, code)
                else -> stringResource(R.string.bandsettings_nav_build, code)
            }
            ListRow(
                title = stringResource(R.string.bandsettings_nav_version),
                subtitle = value,
                leading = { IconTile(icon) },
            )
        }
        if (update && bundled != null) {
            row {
                ListRow(
                    title = stringResource(R.string.bandsettings_nav_update, bundled.manifest.versionName),
                    subtitle = stringResource(R.string.bandsettings_nav_update_sub),
                    enabled = enabled,
                    onClick = onUpdate,
                    leading = { IconTile(R.drawable.ic_sync) },
                    trailing = { PillButton(stringResource(R.string.band_update), onUpdate, enabled = enabled) },
                )
            }
        }
        if (app.canRemove) {
            row {
                ListRow(
                    title = stringResource(R.string.bandsettings_nav_remove),
                    subtitle = stringResource(R.string.bandsettings_nav_remove_sub),
                    enabled = enabled,
                    onClick = onRemove,
                    leading = { IconTile(R.drawable.ic_delete_outline, container = c.roseContainer, content = c.onRoseContainer) },
                )
            }
        }
    }
}
