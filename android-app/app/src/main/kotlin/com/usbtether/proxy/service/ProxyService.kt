package com.usbtether.proxy.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.usbtether.proxy.MainActivity
import com.usbtether.proxy.R
import com.usbtether.proxy.proxy.ProxyStateHolder
import com.usbtether.proxy.proxy.Socks5Server
import com.usbtether.proxy.proxy.formatBytes
import java.io.IOException
import java.util.concurrent.Executors

class ProxyService : Service() {

    companion object {
        const val ACTION_START = "com.usbtether.proxy.action.START"
        const val ACTION_STOP = "com.usbtether.proxy.action.STOP"
        const val ACTION_RESET_COUNTERS = "com.usbtether.proxy.action.RESET_COUNTERS"

        private const val CHANNEL_ID = "usb_tether_proxy_channel"
        private const val NOTIFICATION_ID = 1080
        private const val STATS_INTERVAL_MS = 1000L

        fun start(context: Context) {
            val intent = Intent(context, ProxyService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ProxyService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun resetCounters(context: Context) {
            val intent = Intent(context, ProxyService::class.java).apply {
                action = ACTION_RESET_COUNTERS
            }
            context.startService(intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "proxy-service-ctrl").apply { isDaemon = true }
    }

    private var server: Socks5Server? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val statsTicker = object : Runnable {
        override fun run() {
            val s = server
            if (s != null && s.isRunning) {
                syncStateFromServer(s)
                updateNotification(s)
                mainHandler.postDelayed(this, STATS_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerNetworkMonitor()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProxyAndService()
                return START_NOT_STICKY
            }

            ACTION_RESET_COUNTERS -> {
                server?.resetCounters()
                ProxyStateHolder.update {
                    it.copy(bytesSent = 0L, bytesReceived = 0L, totalConnections = 0L)
                }
                val s = server
                if (s != null && s.isRunning) {
                    updateNotification(s)
                } else {
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            else -> {
                startForegroundWithNotification(
                    title = "USB Tether başlatılıyor…",
                    content = "127.0.0.1:${Socks5Server.DEFAULT_PORT}",
                )
                startProxy()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(statsTicker)
        unregisterNetworkMonitor()
        stopServerNow()
        releaseWakeLock()
        controlExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startProxy() {
        controlExecutor.execute {
            val existing = server
            if (existing != null && existing.isRunning) {
                mainHandler.post {
                    syncStateFromServer(existing)
                    updateNotification(existing)
                }
                return@execute
            }

            val newServer = Socks5Server(
                host = Socks5Server.DEFAULT_HOST,
                port = Socks5Server.DEFAULT_PORT,
            )

            try {
                newServer.start()
                server = newServer
                acquireWakeLock()
                mainHandler.post {
                    ProxyStateHolder.setError(null)
                    syncStateFromServer(newServer)
                    updateNotification(newServer)
                    mainHandler.removeCallbacks(statsTicker)
                    mainHandler.postDelayed(statsTicker, STATS_INTERVAL_MS)
                }
            } catch (e: IOException) {
                mainHandler.post {
                    ProxyStateHolder.update {
                        it.copy(
                            isRunning = false,
                            activeConnections = 0,
                            startedAtMillis = null,
                            errorMessage = "Sunucu başlatılamadı (127.0.0.1:${Socks5Server.DEFAULT_PORT}): ${e.localizedMessage ?: e.javaClass.simpleName}",
                        )
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            } catch (e: SecurityException) {
                mainHandler.post {
                    ProxyStateHolder.update {
                        it.copy(
                            isRunning = false,
                            activeConnections = 0,
                            startedAtMillis = null,
                            errorMessage = "İzin hatası: ${e.localizedMessage ?: e.javaClass.simpleName}",
                        )
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun stopProxyAndService() {
        mainHandler.removeCallbacks(statsTicker)
        controlExecutor.execute {
            stopServerNow()
            releaseWakeLock()
            mainHandler.post {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun stopServerNow() {
        val current = server
        server = null
        current?.stop()
        ProxyStateHolder.update {
            it.copy(
                isRunning = false,
                activeConnections = 0,
                startedAtMillis = null,
            )
        }
    }

    private fun syncStateFromServer(s: Socks5Server) {
        ProxyStateHolder.update {
            it.copy(
                isRunning = s.isRunning,
                listenHost = s.host,
                listenPort = s.actualPort,
                activeConnections = s.getActiveConnections(),
                totalConnections = s.getTotalConnections(),
                bytesSent = s.getBytesSent(),
                bytesReceived = s.getBytesReceived(),
                startedAtMillis = s.startedAtMillis,
            )
        }
    }

    private fun startForegroundWithNotification(title: String, content: String) {
        val notification = buildNotification(title, content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(s: Socks5Server) {
        val totalText = formatBytes(s.getBytesSent() + s.getBytesReceived())
        val content = "↑ ${formatBytes(s.getBytesSent())}  ↓ ${formatBytes(s.getBytesReceived())}  •  Toplam: $totalText  •  Aktif: ${s.getActiveConnections()}"
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification("USB Tether Aktif (127.0.0.1:${s.actualPort})", content))
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, ProxyService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_proxy)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.action_stop), stopPendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "USBTether::ProxyWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null && wl.isHeld) {
            runCatching { wl.release() }
        }
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        updateNetworkLabel(cm)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = updateNetworkLabel(cm)
            override fun onLost(network: Network) = updateNetworkLabel(cm)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                updateNetworkLabel(cm)
            }
        }
        networkCallback = callback
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    private fun unregisterNetworkMonitor() {
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        connectivityManager = null
    }

    private fun updateNetworkLabel(cm: ConnectivityManager) {
        val network = cm.activeNetwork
        val caps = if (network != null) cm.getNetworkCapabilities(network) else null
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
