package com.pocketcloud.agent.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publishes the local Cloudora Agent HTTP server over Android NSD/mDNS (_cloudora._tcp.)
 * so other Cloudora devices on the same Wi-Fi can discover it dynamically without hardcoded IPs.
 * Never advertises secrets, private keys, or permanent tokens.
 */
class LanNsdAdvertiser(
    private val context: Context,
) {
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val registered = AtomicBoolean(false)

    fun start(port: Int, deviceId: String, deviceName: String = Build.MODEL ?: "Cloudora Agent") {
        if (port <= 0) return
        stop()
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val safeName = "Cloudora-${deviceName.take(18).replace(Regex("[^a-zA-Z0-9_-]"), "")}-${deviceId.takeLast(4).ifBlank { "node" }}"
            val info = NsdServiceInfo().apply {
                serviceName = safeName
                serviceType = SERVICE_TYPE
                setPort(port)
                setAttribute("deviceId", deviceId.ifBlank { safeName })
                setAttribute("proto", "3")
                setAttribute("caps", "browse,range,upload,resume,stream,e2ee-v2,e2ee-v3")
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    registered.set(true)
                    Log.i(TAG, "NSD registered ${serviceInfo.serviceName} on port $port")
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    registered.set(false)
                    Log.w(TAG, "NSD registration failed: $errorCode")
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    registered.set(false)
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    registered.set(false)
                }
            }
            registrationListener = listener
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "NSD start error: ${it.message}")
        }
    }

    fun stop() {
        val mgr = nsdManager
        val listener = registrationListener
        registrationListener = null
        if (mgr != null && listener != null) {
            runCatching { mgr.unregisterService(listener) }
        }
        registered.set(false)
    }

    companion object {
        private const val TAG = "LanNsdAdvertiser"
        const val SERVICE_TYPE = "_cloudora._tcp."
    }
}
