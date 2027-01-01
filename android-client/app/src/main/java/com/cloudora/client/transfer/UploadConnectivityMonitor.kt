package com.cloudora.client.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/**
 * Monitors Android network connectivity and coordinates exponential backoff + jitter
 * during recoverable Wi-Fi/network interruptions without cancelling active uploads.
 */
object UploadConnectivityMonitor {
    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun currentNetworkLabel(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "Network"
        val net = cm.activeNetwork ?: return "Disconnected"
        val caps = cm.getNetworkCapabilities(net) ?: return "Disconnected"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Online"
        }
    }

    /**
     * Blocks until network connectivity is available (up to [maxWaitMs]) or [shouldCancel] is true.
     * Returns true if connectivity is restored, false if cancelled or timed out.
     */
    fun awaitConnectivity(
        context: Context,
        attempt: Int,
        maxWaitMs: Long = 30L * 60L * 1000L,
        shouldCancel: () -> Boolean = { false },
        onStateChange: (TransferLifecycleState, String) -> Unit = { _, _ -> },
    ): Boolean {
        if (shouldCancel()) return false
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            Thread.sleep(min(30_000L, 1000L shl attempt.coerceIn(0, 5)))
            return !shouldCancel()
        }

        if (!isOnline(context)) {
            onStateChange(TransferLifecycleState.DISCONNECTED, "Wi-Fi disconnected")
            onStateChange(TransferLifecycleState.PAUSED, "Waiting for network to resume...")
            val latch = CountDownLatch(1)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    latch.countDown()
                }
            }
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            var registered = false
            try {
                cm.registerNetworkCallback(req, callback)
                registered = true
                val deadline = System.currentTimeMillis() + maxWaitMs
                while (!shouldCancel() && !isOnline(context) && System.currentTimeMillis() < deadline) {
                    latch.await(1500L, TimeUnit.MILLISECONDS)
                }
            } finally {
                if (registered) {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
            }
            if (shouldCancel() || !isOnline(context)) return false
            onStateChange(TransferLifecycleState.RECONNECTING, "${currentNetworkLabel(context)} connected · Reconnecting...")
            Thread.sleep(800L)
            return !shouldCancel()
        }

        val baseMs = min(30_000L, 1000L shl attempt.coerceIn(0, 5))
        val jitterMs = Random.nextLong(150L, 650L)
        onStateChange(TransferLifecycleState.RECONNECTING, "Reconnecting in ${((baseMs + jitterMs) / 1000)}s...")
        val endAt = System.currentTimeMillis() + baseMs + jitterMs
        while (!shouldCancel() && System.currentTimeMillis() < endAt) {
            Thread.sleep(250L)
        }
        return !shouldCancel()
    }
}
