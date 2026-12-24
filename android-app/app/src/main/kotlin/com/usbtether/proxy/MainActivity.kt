package com.usbtether.proxy

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.usbtether.proxy.proxy.ProxyStateHolder
import com.usbtether.proxy.service.ProxyService
import com.usbtether.proxy.ui.main.MainScreen
import com.usbtether.proxy.ui.theme.USBTetherTheme

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Notification permission is optional for socket operation; start service regardless.
        ProxyService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshInitialNetworkLabel()

        setContent {
            USBTetherTheme {
                val stats by ProxyStateHolder.state.collectAsStateWithLifecycle()
                MainScreen(
                    stats = stats,
                    onStartClick = ::requestStartProxy,
                    onStopClick = { ProxyService.stop(this) },
                    onResetCountersClick = { ProxyService.resetCounters(this) },
                )
            }
        }
    }

    private fun requestStartProxy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        ProxyService.start(this)
    }

    private fun refreshInitialNetworkLabel() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val label = when {
            caps == null -> "Bağlantı yok"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Hücresel veri"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "Diğer ağ"
        }
        ProxyStateHolder.setNetworkLabel(label)
    }
}
