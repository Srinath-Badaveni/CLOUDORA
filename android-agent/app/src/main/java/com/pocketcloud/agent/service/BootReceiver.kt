package com.pocketcloud.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pocketcloud.agent.security.CredentialStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val creds = CredentialStore(context).getCredentials() ?: return
        if (creds.deviceToken.isNotBlank()) {
            runCatching { AgentForegroundService.start(context) }
        }
    }
}
