package club.touchtech.openmemeband.ui.bandsettings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.features.FileJob
import club.touchtech.openmemeband.features.ai.AiProvider
import club.touchtech.openmemeband.features.ai.BandAiFeature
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

private enum class AiHeroState { CONNECTED, READY, NEEDS_KEY, MISSING }

@Composable
fun BandAiScreen() {
    val vm: FeaturesViewModel = viewModel()
    val files: FacesAppsViewModel = viewModel()
    val context = LocalContext.current
    val status by vm.bandAi.collectAsStateWithLifecycle()
    val apps by vm.bandApps.collectAsStateWithLifecycle()
    val bundled by files.bundledAi.collectAsStateWithLifecycle()
    val job by files.job.collectAsStateWithLifecycle()
    val jobFrom by files.jobFrom.collectAsStateWithLifecycle()
    val fileName by files.fileName.collectAsStateWithLifecycle()
    val navigator = nav

    var confirmRemove by remember { mutableStateOf(false) }
    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
    }

    var provider by remember(status.provider) { mutableStateOf(status.provider) }
    var apiKey by remember { mutableStateOf(vm.bandAiApiKey()) }
    var showKey by remember { mutableStateOf(false) }
    var model by remember(status.model) { mutableStateOf(status.model) }
    var baseUrl by remember(status.baseUrl) { mutableStateOf(status.baseUrl) }

    var askInput by remember { mutableStateOf("") }
    var approvalTitle by remember { mutableStateOf("") }
    var approvalBody by remember { mutableStateOf("") }

    CollectBandMessages(files.messages)

    val app = apps?.firstOrNull { it.packageName == BandAiFeature.PACKAGE }
    val installed = app != null
    val working = job is FileJob.Working
    val isLocal = provider == AiProvider.OPENAI &&
        (baseUrl.contains("127.0.0.1") || baseUrl.contains("localhost") || baseUrl.contains("192.168."))
    val state = when {
        !installed -> AiHeroState.MISSING
        !status.hasApiKey && !isLocal -> AiHeroState.NEEDS_KEY
        status.bandConnected -> AiHeroState.CONNECTED
        else -> AiHeroState.READY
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

    PushedScreen(stringResource(R.string.ba_title), onBack = { navigator.back() }, subtitle = subtitle) {
        if (job != FileJob.Idle && jobFrom == Route.BandAi) {
            item(key = "job") { JobCard(job, fileName, files::clearResult) }
        }
        item {
            AiHeroCard(
                state = state,
                model = status.model,
                canInstall = shipped != null,
                busy = working,
                onAction = {
                    if (state == AiHeroState.MISSING) {
                        files.installBundled(shipped, Route.BandAi)
                    } else {
                        vm.openBandAi()
                    }
                },
            )
        }
        item {
            RowGroup {
                row {
                    ListRow(
                        title = stringResource(R.string.ba_mic_row),
                        subtitle = stringResource(if (micGranted) R.string.ba_mic_on else R.string.ba_mic_off),
                        leading = {
                            IconTile(
                                if (micGranted) R.drawable.ic_check_circle else R.drawable.ic_error,
                                container = if (micGranted) Omb.colors.mintContainer else Omb.colors.sunContainer,
                                content = if (micGranted) Omb.colors.onMintContainer else Omb.colors.onSunContainer,
                            )
                        },
                        onClick = {
                            if (!micGranted) {
                                askMic.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                vm.triggerBandAiVoice()
                            }
                        },
                    )
                }
                row {
                    SwitchListRow(
                        title = stringResource(R.string.ba_wake_notify),
                        subtitle = stringResource(R.string.ba_wake_notify_sub),
                        checked = status.wakeNotify,
                    ) { vm.setBandAiWakeNotify(it) }
                }
            }
        }
        item {
            val c = Omb.colors
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.ba_backend_title), style = Omb.text.rowTitle, color = c.text)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AiProvider.entries.forEach { p ->
                        val selected = provider == p
                        PillButton(
                            text = p.label,
                            onClick = {
                                provider = p
                                if (p == AiProvider.GEMINI && model == BandAiFeature.DEFAULT_OPENAI_MODEL) {
                                    model = BandAiFeature.DEFAULT_GEMINI_MODEL
                                } else if (p == AiProvider.OPENAI && model == BandAiFeature.DEFAULT_GEMINI_MODEL) {
                                    model = BandAiFeature.DEFAULT_OPENAI_MODEL
                                }
                            },
                            modifier = Modifier.weight(1f),
                            style = if (selected) PillStyle.FILLED else PillStyle.OUTLINED,
                            content = if (selected) c.onPrimary else c.primary,
                        )
                    }
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(stringResource(R.string.ba_api_key_label)) },
                    placeholder = { Text(stringResource(R.string.ba_api_key_hint)) },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                painterResource(if (showKey) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                                contentDescription = null,
                                tint = c.textSecondary,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text(stringResource(R.string.ba_model_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (provider == AiProvider.OPENAI) {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text(stringResource(R.string.ba_endpoint_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PillButton(
                    text = stringResource(R.string.ba_save_config),
                    onClick = { vm.saveBandAiConfig(provider, apiKey, model, baseUrl) },
                    icon = R.drawable.ic_check,
                )
            }
        }
        item {
            val c = Omb.colors
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.ba_ask_title), style = Omb.text.rowTitle, color = c.text)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = askInput,
                        onValueChange = { askInput = it },
                        placeholder = { Text(stringResource(R.string.ba_ask_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    PillButton(
                        text = stringResource(R.string.bt_search_send),
                        onClick = {
                            if (askInput.isNotBlank()) {
                                vm.askBandAi(askInput)
                                askInput = ""
                            }
                        },
                        enabled = askInput.isNotBlank() && !status.busy,
                        icon = R.drawable.ic_send,
                    )
                }
                if (status.lastAnswer.isNotBlank()) {
                    Text(
                        text = status.lastAnswer,
                        style = Omb.text.rowSub,
                        color = c.textSecondary,
                    )
                }
            }
        }
        item {
            val c = Omb.colors
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.ba_approval_title), style = Omb.text.rowTitle, color = c.text)
                Text(stringResource(R.string.ba_approval_sub), style = Omb.text.rowSub, color = c.textSecondary)
                OutlinedTextField(
                    value = approvalTitle,
                    onValueChange = { approvalTitle = it },
                    label = { Text(stringResource(R.string.ba_approval_head_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = approvalBody,
                    onValueChange = { approvalBody = it },
                    label = { Text(stringResource(R.string.ba_approval_body_hint)) },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                PillButton(
                    text = stringResource(R.string.ba_approval_send),
                    onClick = {
                        vm.sendBandAiApproval(
                            approvalTitle.ifBlank { "Run Agent Step" },
                            approvalBody.ifBlank { "Approve, Retry, or Deny from your wrist." },
                        )
                        approvalTitle = ""
                        approvalBody = ""
                    },
                    icon = R.drawable.ic_notifications_active,
                )
                if (status.lastDecision.isNotBlank()) {
                    Text(
                        text = "Last wrist reply: ${status.lastDecision}",
                        style = Omb.text.rowSub,
                        color = c.primary,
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
                val logText = if (status.logs.isEmpty()) "No activity yet. Open Band AI on your band." else status.logs.takeLast(12).joinToString("\n")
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
                    icon = R.drawable.ic_bolt,
                    enabled = !working,
                    onUpdate = { files.installBundled(shipped, Route.BandAi) },
                    onRemove = { confirmRemove = true },
                )
            }
        }
    }

    if (confirmRemove && app != null) {
        ConfirmDialog(
            question = stringResource(R.string.ba_remove_q),
            confirm = stringResource(R.string.fa_remove),
            onConfirm = {
                confirmRemove = false
                files.uninstallApp(app, Route.BandAi)
            },
            onDismiss = { confirmRemove = false },
        )
    }
}

@Composable
private fun AiHeroCard(
    state: AiHeroState,
    model: String,
    canInstall: Boolean,
    busy: Boolean,
    onAction: () -> Unit,
) {
    val c = Omb.colors
    val ok = state == AiHeroState.CONNECTED || state == AiHeroState.READY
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
                        AiHeroState.CONNECTED -> R.string.ba_status_connected
                        AiHeroState.READY -> R.string.ba_status_ready
                        AiHeroState.NEEDS_KEY -> R.string.ba_status_needs_key
                        AiHeroState.MISSING -> R.string.ba_status_missing
                    },
                ),
                style = Omb.text.meta.copy(fontWeight = Omb.text.chip.fontWeight),
                color = c.onPrimaryContainer,
            )
        }
        Text(
            stringResource(R.string.ba_hero),
            style = Omb.text.cardTitle.copy(fontSize = 20.sp, lineHeight = 25.sp),
            color = c.onPrimaryContainer,
        )
        Text(
            when (state) {
                AiHeroState.CONNECTED -> stringResource(R.string.ba_body_connected, model)
                AiHeroState.READY -> stringResource(R.string.ba_body_ready, model)
                AiHeroState.NEEDS_KEY -> stringResource(R.string.ba_body_needs_key)
                AiHeroState.MISSING -> stringResource(if (canInstall) R.string.ba_body_missing else R.string.ba_body_missing_no_file)
            },
            style = Omb.text.rowSub.copy(lineHeight = 19.sp),
            color = c.onPrimaryContainer,
        )
        if (state == AiHeroState.MISSING) {
            if (canInstall) {
                PillButton(
                    stringResource(R.string.bandsettings_nav_install),
                    onAction,
                    enabled = !busy,
                    icon = R.drawable.ic_upload_file,
                    container = c.onPrimaryContainer,
                    content = c.primaryContainer,
                )
            }
        } else {
            PillButton(
                stringResource(R.string.ba_open_on_band),
                onAction,
                icon = R.drawable.ic_open_in_new,
                container = c.onPrimaryContainer,
                content = c.primaryContainer,
            )
        }
    }
}
