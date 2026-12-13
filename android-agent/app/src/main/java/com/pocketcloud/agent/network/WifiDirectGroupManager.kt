package com.pocketcloud.agent.network

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Manages an Android Wi-Fi Direct (P2P) group on the Agent device so Clients can connect
 * directly to 192.168.49.1:8765 even when the Wi-Fi router has AP/Client Isolation enabled.
 */
class WifiDirectGroupManager(private val context: Context) {
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null

    @Volatile
    var isGroupActive: Boolean = false
        private set

    fun hasP2pPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun startGroup() {
        if (!hasP2pPermission()) {
            Log.w(TAG, "Wi-Fi Direct permission not granted yet; skipping P2P group creation")
            return
        }
        runCatching {
            val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
            val ch = mgr.initialize(context, Looper.getMainLooper(), null) ?: return
            manager = mgr
            channel = ch
            mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    isGroupActive = true
                    Log.i(TAG, "Wi-Fi Direct group created (GO IP 192.168.49.1)")
                    mgr.discoverPeers(ch, null)
                }

                override fun onFailure(reason: Int) {
                    isGroupActive = false
                    Log.w(TAG, "Wi-Fi Direct createGroup failed: reason=$reason")
                    mgr.discoverPeers(ch, null)
                }
            })
        }.onFailure {
            Log.w(TAG, "Wi-Fi Direct init failed: ${it.message}")
        }
    }

    fun stopGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    isGroupActive = false
                }

                override fun onFailure(reason: Int) {
                    isGroupActive = false
                }
            })
        }
        manager = null
        channel = null
    }

    companion object {
        private const val TAG = "WifiDirectGroup"
    }
}
