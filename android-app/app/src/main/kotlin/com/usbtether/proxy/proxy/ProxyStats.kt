package com.usbtether.proxy.proxy

import java.util.Locale

data class ProxyStats(
    val isRunning: Boolean = false,
    val listenHost: String = "127.0.0.1",
    val listenPort: Int = 1080,
    val activeConnections: Int = 0,
    val totalConnections: Long = 0L,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val networkLabel: String = "Kontrol ediliyor…",
    val errorMessage: String? = null,
    val startedAtMillis: Long? = null,
) {
    val listenAddress: String get() = "$listenHost:$listenPort"
    val totalBytes: Long get() = bytesSent + bytesReceived
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    val decimals = if (value >= 100.0) "%.0f" else if (value >= 10.0) "%.1f" else "%.2f"
    return "${String.format(Locale.US, decimals, value)} ${units[unitIndex]}"
}
