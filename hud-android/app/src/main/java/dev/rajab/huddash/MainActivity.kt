package dev.rajab.huddash

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.InputDevice
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** Start/stop, setup and diagnostics. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { HudTheme { MainScreen() } }
    }
}

private data class Device(val name: String, val external: Boolean, val touchscreen: Boolean, val detail: String)

private data class UiState(
    val running: Boolean = false,
    val status: String = "",
    val streaming: Boolean = false,
    val location: Boolean = false,
    val media: Boolean = false,
    val touchService: Boolean = false,
    val devices: List<Device> = emptyList(),
)

private fun Context.granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

private fun readState(c: Context): UiState {
    val listeners = Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners")
    val listener = ComponentName(c, MediaListenerService::class.java).flattenToString()
    return UiState(
        running = HudService.instance != null,
        status = HudService.status,
        streaming = HudService.streaming(),
        location = c.granted(Manifest.permission.ACCESS_FINE_LOCATION),
        media = listeners?.split(':')?.contains(listener) == true,
        touchService = TouchCaptureService.connected(),
        devices = devices(c),
    )
}

private fun devices(c: Context): List<Device> {
    val im = c.getSystemService(InputManager::class.java)
    return im.inputDeviceIds.asList().mapNotNull { im.getInputDevice(it) }.filter { !it.isVirtual }.map { d ->
        val kinds = buildList {
            if (d.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)) add("touchscreen")
            if (d.supportsSource(InputDevice.SOURCE_MOUSE)) add("mouse")
            if (d.supportsSource(InputDevice.SOURCE_KEYBOARD)) add("keys")
        }
        Device(
            name = d.name,
            external = d.isExternal,
            touchscreen = d.supportsSource(InputDevice.SOURCE_TOUCHSCREEN),
            detail = (listOf(if (d.isExternal) "external" else "built-in") + kinds).joinToString(" · "),
        )
    }.sortedWith(compareByDescending<Device> { it.external && it.touchscreen }.thenByDescending { it.external })
}

@Composable
private fun MainScreen() {
    val context = LocalContext.current
    var state by remember { mutableStateOf(readState(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                state = readState(context)
                delay(1000)
            }
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (context.granted(Manifest.permission.ACCESS_FINE_LOCATION)) HudService.start(context)
        state = readState(context)
    }
    val start = {
        if (context.granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
            context.granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            HudService.start(context)
        } else {
            permissions.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.POST_NOTIFICATIONS,
                ),
            )
        }
        state = readState(context)
    }
    val stop = {
        context.stopService(Intent(context, HudService::class.java))
        state = readState(context)
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text("HUD Dash", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Clock, speed, map and music on the car display",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusCard(state, start, stop)

            SectionTitle("Setup")
            SetupCard(
                title = "Location",
                description = "Speed, map position and auto zoom.",
                ok = state.location,
            ) {
                Button(onClick = start) { Text("Allow") }
            }
            SetupCard(
                title = "Song display",
                description = "Shows what is playing. Needs notification access, but only the " +
                    "media player's title and artist are read, never notifications.",
                ok = state.media,
            ) {
                Button(onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                            ComponentName(context, MediaListenerService::class.java).flattenToString(),
                        ),
                    )
                }) { Text("Open settings") }
            }
            SetupCard(
                title = "HUD touch",
                description = "Lets the car display's touch panel zoom and move the map. " +
                    "Uses an accessibility service that reads no screen content.",
                ok = state.touchService,
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                        Text("Accessibility settings")
                    }
                    OutlinedButton(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    }) { Text("App info") }
                }
                Text(
                    "Turn on \"HUD Dash touch\". If Android says it's restricted, open App info, " +
                        "tap \u22ee \u2192 Allow restricted settings, then try again.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            SectionTitle("Options")
            OptionsCard()

            SectionTitle("Input devices")
            DevicesCard(state.devices)
        }
    }
}

@Composable
private fun StatusCard(state: UiState, start: () -> Unit, stop: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (container, content) = when {
        state.streaming -> scheme.primaryContainer to scheme.onPrimaryContainer
        state.running -> scheme.secondaryContainer to scheme.onSecondaryContainer
        else -> scheme.surfaceContainerHigh to scheme.onSurface
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                when {
                    state.streaming -> "On the car display"
                    state.running -> "Running"
                    else -> "Stopped"
                },
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                if (state.running || state.status.startsWith("cannot") || state.status.contains("permission")) {
                    state.status.replaceFirstChar { it.uppercase() }
                } else {
                    "Start, then open the car display's phone mirroring"
                },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
            )
            if (state.running) {
                FilledTonalButton(onClick = stop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
            } else {
                Button(onClick = start, modifier = Modifier.fillMaxWidth()) { Text("Start dashboard") }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp, start = 4.dp),
    )
}

@Composable
private fun SetupCard(title: String, description: String, ok: Boolean, actions: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    if (ok) "On" else "Off",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            Text(description, style = MaterialTheme.typography.bodySmall)
            if (!ok) actions()
        }
    }
}

@Composable
private fun OptionsCard() {
    val context = LocalContext.current
    var touch by remember { mutableStateOf(Prefs.touch(context)) }
    var auto by remember { mutableStateOf(Prefs.autoSwitch(context)) }
    var dots by remember { mutableStateOf(Prefs.showTouches(context)) }
    var angle90 by remember { mutableStateOf(Prefs.angle90(context)) }
    // Volume-down toggles TOUCH from the accessibility service.
    DisposableEffect(context) {
        val sp = Prefs.get(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == Prefs.TOUCH) touch = Prefs.touch(context)
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        onDispose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            SwitchRow("Use HUD touch", "Phone touch pauses while the car display streams. Hold volume-down to toggle.", touch) {
                touch = it
                Prefs.set(context, Prefs.TOUCH, it)
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            SwitchRow("Auto-switch touch", "Touching the phone gives touch back to it (that tap only switches). The car screen takes over after 10 s without phone touches, or when the screen turns off.", auto) {
                auto = it
                Prefs.set(context, Prefs.AUTO_SWITCH, it)
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            SwitchRow("Show touches on the HUD", "Draws a dot where you touch, to check the alignment.", dots) {
                dots = it
                Prefs.set(context, Prefs.SHOW_TOUCHES, it)
                HudService.instance?.setShowTouches(it)
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            SwitchRow("Full-screen touch", "Without it the car only reports touches in a central strip. Applies on the next start.", angle90) {
                angle90 = it
                Prefs.set(context, Prefs.ANGLE_90, it)
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun DevicesCard(devices: List<Device>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val hud = devices.any { it.external && it.touchscreen }
            Text(
                if (hud) "Car touch panel found." else "No external touchscreen yet. It appears here once the car's touch panel connects over Bluetooth.",
                style = MaterialTheme.typography.bodySmall,
                color = if (hud) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            devices.forEach { d ->
                Column {
                    Text(
                        d.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (d.external && d.touchscreen) MaterialTheme.colorScheme.primary else Color.Unspecified,
                    )
                    Text(d.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
