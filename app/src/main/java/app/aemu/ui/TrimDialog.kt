package app.aemu.ui

import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.aemu.R
import app.aemu.core.GuestImage
import app.aemu.core.trim.ApkManifest
import app.aemu.core.trim.AppTrim
import app.aemu.core.trim.FirmwareApp
import app.aemu.core.trim.GoogleGroup
import app.aemu.core.trim.Risk
import app.aemu.core.trim.SystemItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Crop an imported firmware: remove data the running system does not use and uninstall preinstalled apps.
 * Deletion is permanent, so critical packages are not listed at all and the final confirmation lists the packages.
 */
@Composable
fun TrimDialog(img: GuestImage, model: LibraryModel, onDismiss: () -> Unit) {
    val state by model.trim.collectAsState()
    val ctx = LocalContext.current
    var tab by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var selSystem by remember { mutableStateOf(setOf<String>()) }
    var selApps by remember { mutableStateOf(setOf<String>()) }
    var removeData by remember { mutableStateOf(false) }
    var google by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }

    LaunchedEffect(state.system, state.apps) {
        if (!state.loading && !state.running) {
            selSystem = state.system.filter { it.risk == Risk.SAFE }.map { it.id }.toSet()
            selApps = state.apps.filter { it.only32 || it.bluetooth }.map { it.rel }.toSet()
            google = false
        }
    }

    val groupPackages = state.google?.packages?.toSet().orEmpty()
    val apps32Selected = state.system.any { it.id == "apps32" && it.id in selSystem }
    val chosenApps = state.apps.filter {
        it.rel in selApps && !(apps32Selected && it.only32) &&
            !(google && it.pkg?.let { p -> p in groupPackages } == true)
    }
    val systemBytes = state.system.filter { it.id in selSystem }.sumOf { it.bytes }
    val appBytes = chosenApps.sumOf { it.totalBytes }
    val googleBytes = if (google) state.google?.bytes ?: 0L else 0L
    val total = systemBytes + appBytes + googleBytes
    val groupCount = if (google) state.google?.packages?.size ?: 0 else 0
    val count = selSystem.count { id -> state.system.any { it.id == id } } + chosenApps.size + groupCount

    Dialog(onDismissRequest = { if (!state.running) onDismiss() }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text(stringResource(R.string.trim_title), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.trim_warning), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = tab == 0, onClick = { tab = 0 },
                        label = { Text(stringResource(R.string.trim_tab_system)) })
                    FilterChip(selected = tab == 1, onClick = { tab = 1 },
                        label = { Text(stringResource(R.string.trim_tab_apps)) })
                }
                Spacer(Modifier.height(8.dp))
                when {
                    state.error != null ->
                        Text(state.error!!, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error)
                    state.loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        LoadingIndicator(Modifier.size(28.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.trim_scanning))
                    }
                    tab == 0 -> SystemTab(state.system, selSystem, onToggle = { id ->
                        selSystem = if (id in selSystem) selSystem - id else selSystem + id
                    })
                    else -> AppTab(state.apps, query, { query = it }, selApps,
                        onToggle = { key -> selApps = if (key in selApps) selApps - key else selApps + key },
                        onSelectSafe = {
                            selApps = state.apps.filter { it.group == null }.map { it.rel }.toSet()
                        },
                        onClear = { selApps = emptySet() },
                        removeData = removeData, onRemoveData = { removeData = it },
                        googleGroup = state.google, googleChecked = google,
                        onGoogle = { on ->
                            google = on
                            if (on) {
                                val members = state.google?.packages?.toSet().orEmpty()
                                selApps = selApps.filterNot { rel ->
                                    state.apps.any { it.rel == rel && it.pkg?.let { p -> p in members } == true }
                                }.toSet()
                            }
                        },
                        onExport = { model.exportTrimReport(img) })
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                if (state.running) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(state.step, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = model::cancelTrim) { Text(stringResource(R.string.cancel)) }
                    }
                } else {
                    state.report?.let {
                        Text(stringResource(R.string.trim_report_saved, it), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (state.reportError) Text(stringResource(R.string.trim_report_failed),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    if (state.freed >= 0) {
                        Text(stringResource(R.string.trim_done, Formatter.formatShortFileSize(ctx, state.freed)),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        if (state.failed > 0) Text(stringResource(R.string.trim_failed),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(4.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.trim_selected, count, Formatter.formatShortFileSize(ctx, total)),
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Button(onClick = { confirm = true }, enabled = total > 0) {
                            Text(stringResource(R.string.trim_apply))
                        }
                    }
                }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.trim_confirm_title)) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.trim_confirm_text, count, Formatter.formatShortFileSize(ctx, total)))
                    if (removeData) {
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.trim_confirm_data), style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(8.dp))
                    if (google) state.google?.packages?.forEach {
                        Text("• $it", style = MaterialTheme.typography.bodySmall)
                    }
                    chosenApps.forEach { Text("• ${it.pkg ?: it.label}", style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    confirm = false
                    model.applyTrim(img, selSystem, selApps, removeData, google)
                }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.trim_apply))
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SystemTab(items: List<SystemItem>, selected: Set<String>, onToggle: (String) -> Unit) {
    val ctx = LocalContext.current
    if (items.isEmpty()) {
        Text(stringResource(R.string.trim_system_empty), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
        items(items, key = { it.id }) { item ->
            Row(Modifier.fillMaxWidth().clickable { onToggle(item.id) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = item.id in selected, onCheckedChange = { onToggle(item.id) })
                Column(Modifier.weight(1f)) {
                    Text(systemLabel(item.id), style = MaterialTheme.typography.bodyLarge)
                    Text(riskLabel(item.risk), style = MaterialTheme.typography.bodySmall,
                        color = if (item.risk == Risk.SAFE) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error)
                    item.note?.let { n ->
                        Text(noteLabel(n), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(Formatter.formatShortFileSize(ctx, item.bytes), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun AppTab(
    apps: List<FirmwareApp>,
    query: String,
    onQuery: (String) -> Unit,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onSelectSafe: () -> Unit,
    onClear: () -> Unit,
    removeData: Boolean,
    onRemoveData: (Boolean) -> Unit,
    googleGroup: GoogleGroup?,
    googleChecked: Boolean,
    onGoogle: (Boolean) -> Unit,
    onExport: () -> Unit,
) {
    val ctx = LocalContext.current
    Column {
        if (googleGroup != null) {
            Row(Modifier.fillMaxWidth().clickable { onGoogle(!googleChecked) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = googleChecked, onCheckedChange = onGoogle)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.trim_google_group), style = MaterialTheme.typography.bodyLarge)
                    Text(googleGroup.packages.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(Formatter.formatShortFileSize(ctx, googleGroup.bytes),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider()
        }
        OutlinedTextField(value = query, onValueChange = onQuery, singleLine = true,
            label = { Text(stringResource(R.string.trim_search)) }, modifier = Modifier.fillMaxWidth())
        Row {
            TextButton(onClick = onSelectSafe) { Text(stringResource(R.string.trim_select_safe)) }
            TextButton(onClick = onClear) { Text(stringResource(R.string.trim_clear)) }
            TextButton(onClick = onExport) { Text(stringResource(R.string.trim_report)) }
        }
        Row(Modifier.fillMaxWidth().clickable { onRemoveData(!removeData) }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = removeData, onCheckedChange = onRemoveData)
            Column {
                Text(stringResource(R.string.trim_remove_data), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.trim_remove_data_sub), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val members = googleGroup?.packages?.toSet().orEmpty()
        val shown = apps.filter { app ->
            !(googleChecked && app.pkg?.let { p -> p in members } == true) &&
                (query.isBlank() || app.label.contains(query, true) ||
                    app.pkg.orEmpty().contains(query, true) || app.rel.contains(query, true))
        }
        if (shown.isEmpty()) {
            Text(stringResource(R.string.trim_app_empty), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
            items(shown, key = { it.rel }) { app ->
                AppRow(app, app.rel in selected, onToggle)
                HorizontalDivider()
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppRow(app: FirmwareApp, checked: Boolean, onToggle: (String) -> Unit) {
    val ctx = LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, app.rel) {
        value = withContext(Dispatchers.IO) { AppIcons.load(app) }
    }
    Row(Modifier.fillMaxWidth()
        .combinedClickable(
            onClick = { onToggle(app.rel) },
            onLongClick = {
                app.pkg?.let { pkg ->
                    runCatching {
                        ctx.getSystemService(android.content.ClipboardManager::class.java)
                            ?.setPrimaryClip(android.content.ClipData.newPlainText("package", pkg))
                    }
                    android.widget.Toast.makeText(ctx, ctx.getString(R.string.trim_pkg_copied, pkg),
                        android.widget.Toast.LENGTH_SHORT).show()
                }
            },
        )
        .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = { onToggle(app.rel) })
        bitmap?.let {
            Image(bitmap = it.asImageBitmap(), contentDescription = null,
                modifier = Modifier.size(40.dp).padding(end = 8.dp))
        } ?: Spacer(Modifier.size(40.dp).padding(end = 8.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(app.pkg ?: app.rel, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (app.only32) Tag(stringResource(R.string.trim_only32),
                    MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                if (app.bluetooth) Tag(stringResource(R.string.trim_bluetooth),
                    MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                if (app.bluetoothHint) Tag(stringResource(R.string.trim_bluetooth),
                    MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant)
                if (app.group == "play") Tag(stringResource(R.string.trim_play),
                    MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                if (app.group == "google") Tag(stringResource(R.string.trim_google),
                    MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                if (app.usedBy > 0) Tag(stringResource(R.string.trim_used_by, app.usedBy),
                    MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                if (app.sharedWith > 0) Tag(stringResource(R.string.trim_shared_uid, app.sharedWith),
                    MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(Formatter.formatShortFileSize(ctx, app.totalBytes), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Tag(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(6.dp)) {
        Text(text, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
    }
}

@Composable
private fun systemLabel(id: String): String = stringResource(
    when (id) {
        "apps32" -> R.string.trim_system_apps32
        "framework_arm" -> R.string.trim_system_framework_arm
        "dalvik_arm" -> R.string.trim_system_dalvik_arm
        "dalvik_orphan" -> R.string.trim_system_dalvik_orphan
        "oat_arm" -> R.string.trim_system_oat_arm
        "system_lib" -> R.string.trim_system_lib
        "vendor_lib" -> R.string.trim_system_vendor_lib
        "vendor_hal32" -> R.string.trim_system_vendor_hal32
        else -> R.string.trim_system_other
    }
)

@Composable
private fun riskLabel(risk: Risk): String = stringResource(
    when (risk) {
        Risk.SAFE -> R.string.trim_risk_safe
        Risk.CAUTION -> R.string.trim_risk_caution
        Risk.EXPERIMENTAL -> R.string.trim_risk_experimental
    }
)

@Composable
private fun noteLabel(note: String): String = when (note) {
    "first_boot" -> stringResource(R.string.trim_note_first_boot)
    else -> ""
}

/** Decoded APK icons, cached by app key; decoding happens off the main thread in [AppRow]. */
private object AppIcons {
    private val cache = HashMap<String, android.graphics.Bitmap?>()

    @Synchronized
    fun load(app: FirmwareApp): android.graphics.Bitmap? {
        if (cache.containsKey(app.rel)) return cache[app.rel]
        val bitmap = AppTrim.orderedApks(app.apks).firstNotNullOfOrNull { apk ->
            ApkManifest.icon(apk)?.let { bytes -> android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
        }
        cache[app.rel] = bitmap
        return bitmap
    }
}
