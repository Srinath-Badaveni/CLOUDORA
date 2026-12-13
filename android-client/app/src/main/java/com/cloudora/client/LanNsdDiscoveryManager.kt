package com.cloudora.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredLanDevice(
    val serviceName: String,
    val deviceId: String,
    val host: String,
    val port: Int,
    val protocolVersion: String = "3",
    val capabilities: String = "",
    val lastSeenMs: Long = System.currentTimeMillis(),
) {
    val baseUrl: String get() = "http://$host:$port"
}

/**
 * Discovers Cloudora V3 Agent devices on the same Wi-Fi using Android NSD/mDNS (_cloudora._tcp.).
 * Discovery never grants authorization on its own; devices must still complete pairing/token auth.
 */
class LanNsdDiscoveryManager(
    private val context: Context,
) {
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val discovering = AtomicBoolean(false)
    private val foundMap = ConcurrentHashMap<String, DiscoveredLanDevice>()

    private val _devices = MutableStateFlow<List<DiscoveredLanDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredLanDevice>> = _devices.asStateFlow()

    fun startDiscovery() {
        if (discovering.get()) return
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    discovering.set(true)
                    Log.i(TAG, "NSD discovery started for $regType")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!service.serviceType.contains("_cloudora._tcp")) return
                    resolveService(mgr, service)
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    foundMap.remove(service.serviceName)
                    emitList()
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    discovering.set(false)
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    discovering.set(false)
                    Log.w(TAG, "NSD startDiscovery failed: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    discovering.set(false)
                }
            }
            discoveryListener = listener
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "NSD discovery init error: ${it.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveService(mgr: NsdManager, service: NsdServiceInfo) {
        runCatching {
            mgr.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val hostAddr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        serviceInfo.hostAddresses.firstOrNull { it is java.net.Inet4Address }?.hostAddress
                            ?: serviceInfo.host?.hostAddress
                    } else {
                        serviceInfo.host?.hostAddress
                    }?.trim().orEmpty()
                    if (hostAddr.isBlank() || serviceInfo.port <= 0) return
                    val attrs = serviceInfo.attributes
                    val devId = attrs["deviceId"]?.toString(Charsets.UTF_8).orEmpty().ifBlank { serviceInfo.serviceName }
                    val proto = attrs["proto"]?.toString(Charsets.UTF_8).orEmpty().ifBlank { "3" }
                    val caps = attrs["caps"]?.toString(Charsets.UTF_8).orEmpty()
                    foundMap[serviceInfo.serviceName] = DiscoveredLanDevice(
                        serviceName = serviceInfo.serviceName,
                        deviceId = devId,
                        host = hostAddr,
                        port = serviceInfo.port,
                        protocolVersion = proto,
                        capabilities = caps,
                    )
                    emitList()
                }
            })
        }
    }

    fun addManualEndpoint(host: String, port: Int = 8765) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank() || port <= 0) return
        val key = "manual:$cleanHost:$port"
        foundMap[key] = DiscoveredLanDevice(
            serviceName = key,
            deviceId = cleanHost,
            host = cleanHost,
            port = port,
            protocolVersion = "3",
            capabilities = "manual",
        )
        emitList()
    }

    fun stopDiscovery() {
        val mgr = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (mgr != null && listener != null) {
            runCatching { mgr.stopServiceDiscovery(listener) }
        }
        discovering.set(false)
    }

    private fun emitList() {
        _devices.value = foundMap.values.sortedByDescending { it.lastSeenMs }
    }

    companion object {
        private const val TAG = "LanNsdDiscovery"
        const val SERVICE_TYPE = "_cloudora._tcp."
    }
}
