package dev.stannybyte.tiledogs

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier

class MainActivity : ComponentActivity() {
    private val model by viewModels<DogsModel>()
    private val updates by viewModels<AppUpdateModel>()
    private var permissionAction: (() -> Unit)? = null
    private var photoDog: String? = null
    private val photoPicker=registerForActivityResult(ActivityResultContracts.PickVisualMedia()){ uri->
        val dog=photoDog
        photoDog=null
        if(uri!=null && dog!=null) model.setPhoto(dog,uri)
    }
    override fun onSaveInstanceState(outState:Bundle){
        outState.putString("photoDog",photoDog)
        super.onSaveInstanceState(outState)
    }
    private var resumedForPresence=false
    private val presenceHandler = Handler(Looper.getMainLooper())
    private val presence = object : Runnable {
        override fun run() {
            refreshNearbyIfAllowed()
            // Lightweight eligibility tick; the radio arbiter spaces actual
            // bounded scans and never starts them in the background.
            presenceHandler.postDelayed(this, ForegroundPresencePolicy.TICK_MS)
        }
    }
    override fun onResume() {
        super.onResume()
        resumedForPresence=true
        model.refreshPermissionState()
        model.startPresence()
        presenceHandler.removeCallbacks(presence)
        presenceHandler.post(presence)
    }
    override fun onPause() {
        resumedForPresence=false
        presenceHandler.removeCallbacks(presence)
        model.cancelScan()
        super.onPause()
    }
    private fun refreshNearbyIfAllowed() {
        if(!resumedForPresence)return
        if (granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            model.startPresence()
            model.scan()
        } else {
            model.refreshPermissionState()
            model.cancelScan()
        }
    }
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = permissionAction
        permissionAction = null
        model.permissionEvent(granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT))
        action?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        photoDog=savedInstanceState?.getString("photoDog")
        setContent {
            DogsAppearanceTheme {
                Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background,
                    contentColor=MaterialTheme.colorScheme.onBackground) {
                DogsScreen(model,
                    openUpdates = { updates.open() },
                    updateAvailable = updates.bannerOffer,
                    downloadUpdate = updates::downloadFromBanner,
                    dismissUpdate = updates::dismissBanner,
                    secure = { secure ->
                        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    },
                    scan = { withNearbyPermissions { model.scan() } },
                    refreshIfAllowed = { refreshNearbyIfAllowed() },
                    operate = { dog, action ->
                        if(granted(Manifest.permission.BLUETOOTH_SCAN)&&granted(Manifest.permission.BLUETOOTH_CONNECT))
                            model.operate(dog,action)
                        else withNearbyPermissions { model.scan(); model.message="Nearby access granted. Tap Ring or Stop again." }
                    },
                    pickPhoto = { id -> photoDog=id;photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    afterSetup = { withNearbyPermissions { model.scan() } },
                    copyDiagnostics = {
                        val clipboard = getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Tag Finder diagnostics", it))
                        model.message = "Redacted diagnostics copied."
                    },
                    shareDiagnostics = {
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, it)
                        }, "Share redacted diagnostics"))
                    },
                    enableBluetooth = {
                        withNearbyPermissions {
                            if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED) {
                                try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                                catch (_: SecurityException) { model.message = NEARBY_DENIED_MESSAGE }
                                catch (_: android.content.ActivityNotFoundException) { model.message = "Turn Bluetooth on in Android settings." }
                            } else model.message = NEARBY_DENIED_MESSAGE
                        }
                    },
                    openAppSettings = {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:"+packageName)))
                    }
                )
                AppUpdatesDialog(updates,install={
                    updates.install(
                        canProceed={resumedForPresence && !model.loading && model.activeDog==null &&
                            model.dogs.none { it.mayBeRinging||it.activeAction!=null }},
                        openPermission={
                            if(!resumedForPresence)false else runCatching {
                                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    android.net.Uri.parse("package:"+packageName)))
                                true
                            }.getOrDefault(false)
                        }
                    )
                },confirm={
                    updates.confirm { intent->
                        if(!resumedForPresence)false else runCatching{startActivity(intent);true}.getOrDefault(false)
                    }
                })
                }
            }
        }
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private fun withNearbyPermissions(action: () -> Unit) {
        val required = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val absent = required.filterNot(::granted)
        if (absent.isEmpty()) { action(); return }
        permissionAction = {
            if (required.all(::granted)) action()
            else model.message = NEARBY_DENIED_MESSAGE
        }
        permissionLauncher.launch(absent.toTypedArray())
    }
}
