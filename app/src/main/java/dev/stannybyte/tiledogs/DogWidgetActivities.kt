package dev.stannybyte.tiledogs

import android.app.Activity
import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Required launcher configuration Activity. Exported solely for the Android
 * widget host. Validate the supplied widget ID and provider. Configuration can
 * reveal safe local dog names only in its visible UI; returning RESULT_OK does
 * NOT authenticate, connect, ring or stop anything.
 */
class DogWidgetConfigureActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var profiles by mutableStateOf<List<DogProfile>>(emptyList())
    private var loading by mutableStateOf(true)
    private var saving by mutableStateOf(false)
    private var error by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        setResult(Activity.RESULT_CANCELED, resultIntent())
        if (intent.action != AppWidgetManager.ACTION_APPWIDGET_CONFIGURE || !DogWidgets.ownWidget(this, widgetId)) {
            finish()
            return
        }
        setContent {
            WidgetPanel(title = "Choose tracker") {
                Text("Add a one-tap Ring and Stop shortcut to your home screen.", color = Muted)
                if (loading) CircularProgressIndicator()
                else if (profiles.isEmpty()) Text(error.ifBlank { "Add a tracker in Tag Finder before creating a widget." })
                else {
                    profiles.forEach { profile ->
                        OutlinedButton(
                            onClick = { select(profile.id) }, enabled = !saving,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(profile.name) }
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { finish() }, modifier = Modifier.align(Alignment.End), enabled = !saving) {
                    Text("Cancel")
                }
            }
        }
        scope.launch {
            try {
                val runtime = DogWidgets.runtime(this@DogWidgetConfigureActivity)
                if (runtime == null) error = "Open Tag Finder before adding a widget."
                else {
                    val rows = withTimeoutOrNull(6_000L) { runtime.profiles() }
                    if (rows == null) error = "Trackers could not be loaded. Try again."
                    else profiles = rows.filter { DogWidgetTarget.validDogId(it.id) && it.assignmentRevision >= 0 }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "Trackers could not be loaded. Try again." }
            finally { loading = false }
        }
    }

    private fun resultIntent() = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)

    private fun select(dogId: String) {
        if (saving || !DogWidgets.ownWidget(this, widgetId)) return
        saving = true
        scope.launch {
            try {
                if (DogWidgets.configure(this@DogWidgetConfigureActivity, widgetId, dogId)) {
                    setResult(Activity.RESULT_OK, resultIntent())
                    finish()
                } else error = "This tracker is no longer available. Choose another tracker."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "Could not save this widget. Try again." }
            finally { saving = false }
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

/**
 * Non-exported foreground Activity entered directly by a launcher PendingIntent.
 * Users get immediate command progress. A permission grant, process recreation,
 * return from background or stale binding never replays the initial click.
 */
class DogWidgetActionActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var prepareJob: Job? = null
    private var target: DogWidgetTarget? = null
    private var profile by mutableStateOf<DogProfile?>(null)
    private var busy by mutableStateOf(false)
    private var valid by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var permissionNeeded by mutableStateOf(false)
    private var autoAttempted = true
    private var resumed = false
    private val widgetContext get() = applicationContext
    private val runtime get() = DogWidgets.runtime(widgetContext)

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionNeeded = missingPermissions().isNotEmpty()
        message = if (permissionNeeded) "Allow the required permissions in Android settings."
        else "Permission granted. Tap Ring or Stop again."
        // Deliberately no continuation of a previously requested command.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = if (intent.action == DogWidgets.ACTION_COMMAND) DogWidgetTarget.parse(intent.dataString) else null
        // A restored Activity never issues a command automatically, including
        // task/history restarts and process-death recovery.
        autoAttempted = !WidgetLaunchPolicy.autoStart(
            restored = savedInstanceState != null,
            fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        )
        setContent {
            val rt = runtime
            if (rt == null || target == null) {
                WidgetPanel("Tag Finder") {
                    Text("This widget is unavailable.")
                    TextButton(onClick = { finish() }) { Text("Close") }
                }
            } else {
                val states by rt.states.collectAsState()
                val state = target?.dogId?.let(states::get)
                val active = state?.activeAction
                val otherBusy = states.any { (id, value) -> id != target?.dogId && value.activeAction != null }
                WidgetPanel(profile?.name ?: "Tag Finder") {
                    if (active != null || busy) CircularProgressIndicator()
                    Text(
                        message.ifBlank { if (busy) "Checking tracker…" else progressLabel(state) },
                        color = if (state?.phase == ConnectionPhase.FAILED || state?.phase == ConnectionPhase.STOP_UNCONFIRMED)
                            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    )
                    if (valid) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { submit(RingAction.RING) },
                                enabled = !busy && active == null && !otherBusy && !permissionNeeded,
                                modifier = Modifier.weight(1f)) { Text("Ring") }
                            OutlinedButton(onClick = { submit(RingAction.STOP) },
                                enabled = !busy && active != RingAction.STOP && !otherBusy && !permissionNeeded,
                                modifier = Modifier.weight(1f)) { Text("Stop") }
                        }
                        if (permissionNeeded) Button(onClick = { requestPermissionsOnly() }, enabled = !busy,
                            modifier = Modifier.fillMaxWidth()) { Text("Allow access") }
                    }
                    if (active != null || state?.mayBeRinging == true) Text(
                        "Closing does not stop the tracker. You can use Stop on its widget anytime.",
                        color = Muted, style = MaterialTheme.typography.bodySmall
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = {
                            startActivity(Intent(this@DogWidgetActionActivity, MainActivity::class.java))
                            finish()
                        }) { Text("Open app") }
                        TextButton(onClick = { finish() }) { Text("Close") }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val initial = target ?: return
        if (!autoAttempted) {
            autoAttempted = true
            submit(initial.action)
        } else if (!busy) {
            prepareJob = scope.launch { validate(initial) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Marker documents non-replay behaviour; any restored instance is safe
        // regardless of which lifecycle phase the first process reached.
        outState.putBoolean("widget_initial_click_consumed", true)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        // Cancellation is only of local preparation. A shared command already
        // accepted from the explicit user click belongs to the coordinator;
        // Stop is an independent, authenticated request.
        resumed = false
        prepareJob?.cancel()
        super.onPause()
    }

    private fun missingPermissions(): Array<String> =
        runtime?.requiredPermissions()?.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            ?.toTypedArray() ?: emptyArray()

    private fun requestPermissionsOnly() {
        val absent = missingPermissions()
        if (absent.isNotEmpty()) permissionLauncher.launch(absent)
        else {
            permissionNeeded = false
            message = "Tap Ring or Stop."
        }
    }

    private fun foreground() =
        WidgetLaunchPolicy.foreground(
            resumed = resumed,
            closing = isFinishing || isDestroyed,
            unlocked = getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
        )

    private suspend fun validate(initial: DogWidgetTarget): Boolean {
        val rt = runtime ?: return false.also { message = "Open Tag Finder and try again." }
        return try {
            val owns = DogWidgets.ownWidget(widgetContext, initial.widgetId)
            val binding = DogWidgets.boundId(widgetContext, initial.widgetId)
            val rows = withTimeoutOrNull(5_000L) { rt.profiles() }
                ?: return false.also { valid = false; message = "Trackers could not be loaded. Try again." }
            val found = rows.singleOrNull { it.id == initial.dogId }
            val rejected = initial.rejection(owns, binding, found?.assignmentRevision)
            if (rejected != null) {
                valid = false
                profile = null
                message = "This widget changed. Return home and use its updated shortcut."
                DogWidgets.refresh(widgetContext)
                false
            } else {
                profile = found
                valid = true
                permissionNeeded = missingPermissions().isNotEmpty()
                true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            valid = false
            message = "Trackers could not be loaded. Open Tag Finder and try again."
            false
        }
    }

    private fun submit(action: RingAction) {
        if (busy) return
        val initial = target ?: return
        if (action != RingAction.RING && action != RingAction.STOP) return
        busy = true
        message = ""
        prepareJob?.cancel()
        prepareJob = scope.launch {
            try {
                if (!validate(initial)) return@launch
                if (permissionNeeded) {
                    message = "Allow access, then tap Ring or Stop again."
                    return@launch
                }
                if (!foreground()) {
                    message = "Tap Ring or Stop while Tag Finder is open."
                    return@launch
                }
                // Check mapping once again after the suspended profile read.
                // The coordinator must re-resolve the current assignment atomically
                // with accepting the command (even if a tracker changes now).
                if (!DogWidgets.ownWidget(widgetContext, initial.widgetId) ||
                    DogWidgets.boundId(widgetContext, initial.widgetId) != initial.dogId) {
                    valid = false
                    message = "This widget changed. Return home and use its updated shortcut."
                    DogWidgets.refresh(widgetContext)
                    return@launch
                }
                val rt = runtime ?: return@launch
                when (rt.request(initial.dogId, action, initial.assignmentRevision)) {
                    WidgetSubmitResult.ACCEPTED -> message = ""
                    WidgetSubmitResult.INSTALLER_ACTIVE -> message = "Finish or cancel the app update before ringing."
                    WidgetSubmitResult.BUSY -> message = "Another tracker command is in progress. Try again shortly."
                    WidgetSubmitResult.PERMISSION_REQUIRED -> {
                        permissionNeeded = missingPermissions().isNotEmpty()
                        message = "Allow access in Android settings, then tap again."
                    }
                    WidgetSubmitResult.STALE_ASSIGNMENT, WidgetSubmitResult.NOT_FOUND -> {
                        valid = false
                        profile = null
                        message = "The tracker changed. Return home and use the updated widget."
                        DogWidgets.refresh(widgetContext)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Command not confirmed. Use Stop if the tracker might be ringing." }
            finally { busy = false }
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

private fun progressLabel(state: WidgetCommandState?): String {
    if (state == null) return "Tap Ring or Stop."
    if (state.detail.isNotBlank()) return state.detail
    return when (state.phase) {
        ConnectionPhase.SCANNING -> "Finding tracker…"
        ConnectionPhase.RETRYING -> "Trying again…"
        ConnectionPhase.CONNECTING -> "Connecting…"
        ConnectionPhase.AUTHENTICATING -> "Checking authorisation…"
        ConnectionPhase.SENDING -> "Sending command…"
        ConnectionPhase.DEVICE_ACKNOWLEDGED -> "Command acknowledged."
        ConnectionPhase.OUT_OF_RANGE -> "Tracker not found nearby."
        ConnectionPhase.STOP_UNCONFIRMED -> "Stop not confirmed. Try again."
        ConnectionPhase.FAILED -> "Command not confirmed. Try again."
        else -> "Tap Ring or Stop."
    }
}

@Composable
private fun WidgetPanel(title: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    DogsAppearanceTheme {
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding().padding(20.dp),
            contentAlignment = Alignment.Center) {
            Surface(modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth(),
                shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(2.dp))
                    content()
                }
            }
        }
    }
}
