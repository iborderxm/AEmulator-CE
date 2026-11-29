package app.aemu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.aemu.R
import app.aemu.core.GuestImage

/**
 * Packs the firmware tree into a .tar.gz on the shared storage. The archive is written entry by entry,
 * so the dialog stays open (and the machine cannot be started) until it finishes or is cancelled.
 */
@Composable
fun ExportDialog(img: GuestImage, model: LibraryModel, onDismiss: () -> Unit) {
    val st by model.export.collectAsState()
    Dialog(onDismissRequest = { if (!st.running) onDismiss() }) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
            Column(Modifier.padding(24.dp)) {
                Text(stringResource(R.string.export_fw_title), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text(img.name, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(18.dp))
                when {
                    st.running -> {
                        LinearProgressIndicator(
                            progress = { if (st.progress in 0f..1f) st.progress else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        val pct = if (st.progress in 0f..1f) "${(st.progress * 100).toInt()}% · " else ""
                        Text(pct + st.step, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    st.error != null -> Text(st.error ?: "", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error)
                    st.cancelled -> Text(stringResource(R.string.export_fw_cancelled),
                        style = MaterialTheme.typography.bodyMedium)
                    st.path != null -> {
                        Text(stringResource(R.string.export_fw_done), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(4.dp))
                        Text(st.path ?: "", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (st.running) TextButton(onClick = model::cancelExport) { Text(stringResource(R.string.cancel)) }
                    else TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) }
                }
            }
        }
    }
}
