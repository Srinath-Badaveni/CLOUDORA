package com.pocketcloud.agent.capsule

import android.content.Context
import org.json.JSONObject

/**
 * Agent-side Time Capsule release helper.
 * Tracks local encrypted capsule attachment availability without ever storing plaintext.
 */
object CapsuleReleaseManager {
    private const val PREFS = "cloudora_agent_capsules_v1"

    fun recordReleaseCheck(context: Context, capsuleId: String, state: String) {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().putString(
            "cap_$capsuleId",
            JSONObject().apply {
                put("capsuleId", capsuleId)
                put("state", state)
                put("checkedAtMs", System.currentTimeMillis())
            }.toString()
        ).apply()
    }
}
