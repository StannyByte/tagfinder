package dev.stannybyte.tiledogs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val settingsCardShape = RoundedCornerShape(12.dp)

/** Full-screen in-app settings page. Every entry maps to an existing sheet,
 * dialog or action from the former overflow menu; no navigation dependency. */
@Composable
internal fun SettingsScreen(
    model: DogsModel,
    appearance: Appearance,
    grid: Boolean,
    compactList: Boolean,
    basemapAllowed: Boolean,
    clearingTiles: Boolean,
    tileNotice: String,
    onBack: () -> Unit,
    onOrganise: () -> Unit,
    onHidden: () -> Unit,
    onAppearance: () -> Unit,
    onRingSettings: () -> Unit,
    onConnectionMode: () -> Unit,
    onCheckNearby: () -> Unit,
    onDiagnostics: () -> Unit,
    onToggleBasemap: () -> Unit,
    onMapSignOut: () -> Unit,
    onDisableMap: () -> Unit,
    onAbout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dogs = model.dogs
    val hiddenDogs = model.hiddenDogs
    val hasTrackerRows = dogs.size > 1 || hiddenDogs.isNotEmpty()
    val appearanceSummary = "${appearance.label} · ${if (grid) "Grid" else "List"} · ${if (compactList) "Compact" else "Comfortable"}"
    val ringSummary = "Volume ${volumeLabel(model.ringConfig.volume)} · Auto-stop ${model.ringConfig.durationSeconds}s"
    val connectionSummary = if (model.warmConnections) "Fast" else "Shared-friendly"

    Column(modifier) {
        Row(Modifier.fillMaxWidth().height(58.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack, modifier = Modifier.semantics { contentDescription = "Back" }) { BackIcon(Focus) }
            Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 2.dp))
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (hasTrackerRows) {
                SettingsSection("Trackers") {
                    if (dogs.size > 1) {
                        SettingsRow("Organise trackers", value = "Reorder the Trackers list", onClick = onOrganise)
                        if (hiddenDogs.isNotEmpty()) SettingsDivider()
                    }
                    if (hiddenDogs.isNotEmpty())
                        SettingsRow("Hidden trackers", value = "${hiddenDogs.size} hidden on this phone", onClick = onHidden)
                }
            }
            SettingsSection("Appearance") {
                SettingsRow("Appearance", value = appearanceSummary, onClick = onAppearance)
            }
            SettingsSection("Ringing & connection") {
                SettingsRow("Ring settings", value = ringSummary, onClick = onRingSettings)
                SettingsDivider()
                SettingsRow("Connection mode", value = connectionSummary, onClick = onConnectionMode)
            }
            SettingsSection("Alerts & tools") {
                SettingsRow("Check nearby", value = "Scan for nearby trackers now", onClick = onCheckNearby)
                SettingsDivider()
                SettingsRow("Diagnostics", value = "Live logging, copy or share a redacted log", onClick = onDiagnostics)
            }
            if (model.mapEnabled) {
                SettingsSection("Tile Network map") {
                    SettingsRow("Map basemap", value = if (basemapAllowed) "On" else "Off",
                        enabled = !clearingTiles, toggle = basemapAllowed, onClick = onToggleBasemap)
                    SettingsDivider()
                    SettingsRow("Sign out of Tile Network", onClick = onMapSignOut)
                    SettingsDivider()
                    SettingsRow("Disable & clear Map", color = MaterialTheme.colorScheme.error, onClick = onDisableMap)
                }
                if (tileNotice.isNotBlank()) SettingsNotice(tileNotice)
                if (model.mapNotice.isNotBlank()) SettingsNotice(model.mapNotice)
            }
            SettingsSection("About & privacy") {
                SettingsRow("About & privacy", value = "Version, updates, licences and privacy", onClick = onAbout)
            }
        }
    }
}

private fun volumeLabel(volume: RingVolume) = volume.name.lowercase().replaceFirstChar { it.uppercase() }

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 18.dp, bottom = 6.dp))
        Surface(Modifier.fillMaxWidth(), shape = settingsCardShape, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
private fun SettingsRow(
    label: String,
    value: String? = null,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface,
    toggle: Boolean? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 16.sp, color = if (enabled) color else Muted.copy(alpha = .45f))
            if (value != null) Text(value, color = Muted, fontSize = 12.sp)
        }
        if (toggle != null) {
            Spacer(Modifier.width(12.dp))
            Switch(checked = toggle, onCheckedChange = { onClick() }, enabled = enabled)
        } else {
            Spacer(Modifier.width(12.dp))
            RowChevron(if (enabled) Muted else SubtleTint)
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(start = 14.dp), color = MaterialTheme.colorScheme.outline)
}

@Composable
private fun SettingsNotice(text: String) {
    Text(text, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
}

@Composable
private fun RowChevron(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.8.dp.toPx()
        drawLine(tint, Offset(size.width * .35f, size.height * .2f),
            Offset(size.width * .65f, size.height * .5f), stroke, StrokeCap.Round)
        drawLine(tint, Offset(size.width * .65f, size.height * .5f),
            Offset(size.width * .35f, size.height * .8f), stroke, StrokeCap.Round)
    }
}

@Composable
private fun BackIcon(tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val stroke = 2.dp.toPx()
        val y = size.height * .5f
        drawLine(tint, Offset(size.width * .82f, y), Offset(size.width * .2f, y), stroke, StrokeCap.Round)
        drawLine(tint, Offset(size.width * .2f, y), Offset(size.width * .44f, size.height * .26f), stroke, StrokeCap.Round)
        drawLine(tint, Offset(size.width * .2f, y), Offset(size.width * .44f, size.height * .74f), stroke, StrokeCap.Round)
    }
}
