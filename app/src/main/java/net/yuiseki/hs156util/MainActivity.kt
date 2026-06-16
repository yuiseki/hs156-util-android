package net.yuiseki.hs156util

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import net.yuiseki.hs156util.ui.CaptureScreen
import net.yuiseki.hs156util.ui.PingScreen
import net.yuiseki.hs156util.ui.WifiScreen

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val vm: MainViewModel = viewModel()
                val state by vm.state.collectAsState()

                val permLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { granted -> vm.onPermissionResult(granted) }

                // 起動時: 位置情報権限を確認/要求 (SSID 読み取りに必須)
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    val granted = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) vm.onPermissionResult(true)
                    else permLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                }

                Scaffold { inner ->
                    val m = Modifier.padding(inner)
                    when (state.stage) {
                        Stage.WIFI -> WifiScreen(
                            modifier = m,
                            state = state,
                            onRequestPermission = {
                                permLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                            },
                        )

                        Stage.PING -> PingScreen(
                            modifier = m,
                            state = state,
                            onRetry = vm::runPing,
                            onBack = vm::backToWifi,
                        )

                        Stage.CAPTURE -> CaptureScreen(
                            modifier = m,
                            state = state,
                            onSelectInterval = vm::setInterval,
                            onToggleSkipNoFix = vm::setSkipWhenNoFix,
                            onToggleReLog = vm::setReLogging,
                            onToggleCapture = vm::toggleCapture,
                            onBack = vm::backToWifi,
                        )
                    }
                }
            }
        }
    }
}
