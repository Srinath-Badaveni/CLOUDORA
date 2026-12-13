package com.pocketcloud.agent.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LocalSend-inspired UDP Multicast peer announcer (224.0.0.167:8766) complementing NSD/mDNS.
 * Broadcasts only non-sensitive device metadata (deviceId, model, port, proto=3).
 */
class LanMulticastBeacon(private val context: Context) {
    private val running = AtomicBoolean(false)
    private var scheduler: ScheduledExecutorService? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start(port: Int, deviceId: String, deviceName: String = Build.MODEL ?: "Cloudora Agent") {
        if (port <= 0) return
        stop()
        running.set(true)
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("cloudora_mcast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        val payload = JSONObject().apply {
            put("type", "cloudora_announce")
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("port", port)
            put("proto", 3)
            put("caps", "browse,range,upload,resume,stream,e2ee-v2,e2ee-v3")
        }.toString().toByteArray(Charsets.UTF_8)

        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec
        exec.scheduleWithFixedDelay({
            if (!running.get()) return@scheduleWithFixedDelay
            runCatching {
                val group = InetAddress.getByName(MULTICAST_GROUP)
                MulticastSocket().use { sock ->
                    sock.timeToLive = 2
                    sock.send(DatagramPacket(payload, payload.size, group, MULTICAST_PORT))
                }
            }.onFailure {
                Log.d(TAG, "Multicast announce skipped: ${it.message}")
            }
        }, 0L, 5L, TimeUnit.SECONDS)
    }

    fun stop() {
        running.set(false)
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    companion object {
        private const val TAG = "LanMulticastBeacon"
        const val MULTICAST_GROUP = "224.0.0.167"
        const val MULTICAST_PORT = 8766
    }
}
