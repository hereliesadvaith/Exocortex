package exocortex.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import exocortex.app.ui.ExoTheme
import exocortex.app.ui.Home
import exocortex.app.ui.Screen
import exocortex.app.ui.Setup
import exocortex.app.ui.WatchScreen
import exocortex.app.ui.pal
import exocortex.app.watch.Notifier
import exocortex.app.watch.Watch
import exocortex.app.watch.WatchService

class MainActivity : ComponentActivity() {
    private var needsBluetooth by mutableStateOf(true)
    private var batteryExempt by mutableStateOf(false)
    private var notificationAccess by mutableStateOf(false)
    private var hasLocation by mutableStateOf(false)
    /** A pairing key handed over with `adb shell am start ... --es authkey <hex>`, waiting for a yes. */
    private var offeredKey by mutableStateOf<String?>(null)

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Watch.init(this)
        takeKey(intent)
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) requestBluetooth()
        setContent {
            ExoTheme {
                var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
                BackHandler(screen != Screen.HOME) { screen = Screen.HOME }
                Column(
                    Modifier.fillMaxSize().background(pal.bg).verticalScroll(rememberScrollState())
                        .statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    when (screen) {
                        Screen.HOME -> Home { screen = it }
                        Screen.WATCH -> WatchScreen(
                            Setup(needsBluetooth, ::requestBluetooth, batteryExempt, ::requestBatteryExemption,
                                notificationAccess, ::openNotificationAccess, hasLocation, ::requestLocation),
                        ) { screen = Screen.HOME }
                    }
                    Spacer(Modifier.height(48.dp))
                }
                offeredKey?.let { key ->
                    AlertDialog(
                        onDismissRequest = { offeredKey = null },
                        title = { Text("Use this pairing key?") },
                        text = { Text("A pairing key for the watch was handed to Exocortex (from adb). Use it to log in to the watch? It replaces the current one.") },
                        confirmButton = { TextButton({
                            offeredKey = null
                            runCatching { Watch.setAuthKey(key) }
                                .onSuccess { WatchService.start(this@MainActivity); toast("Pairing key saved") }
                                .onFailure { toast(it.message ?: "Not a pairing key") }
                        }) { Text("Use it") } },
                        dismissButton = { TextButton({ offeredKey = null }) { Text("Cancel") } },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeKey(intent)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun takeKey(i: Intent?) {
        i?.getStringExtra("authkey")?.trim()?.let { offeredKey = it }
        i?.removeExtra("authkey")
    }

    private fun refresh() {
        needsBluetooth = !granted(Manifest.permission.BLUETOOTH_CONNECT)
        batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        hasLocation = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        notificationAccess = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?.contains(ComponentName(this, Notifier::class.java).flattenToString()) == true
        if (!needsBluetooth) WatchService.start(this)
    }

    private fun requestBluetooth() =
        askPermissions.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS))

    private fun requestLocation() = askPermissions.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION))

    private fun openNotificationAccess() =
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(this, Notifier::class.java).flattenToString()))

    @SuppressLint("BatteryLife")   // a personal app that must keep a Bluetooth link: what the exemption is for
    private fun requestBatteryExemption() =
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
}
