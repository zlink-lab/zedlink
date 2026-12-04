package dev.zedlink.app

import android.content.SharedPreferences
import org.json.JSONObject

/**
 * A `thread.send` whose answer never arrived. Only the ids are stored, never the text: after a
 * relaunch the app reconciles by request id (`request.status`) and never sends again by itself.
 */
data class PendingDelivery(
    val id: String,
    val gatewayId: String?,
    val targetId: String?,
    val instanceId: String,
    val epoch: String,
    val threadId: String,
) {
    companion object {
        private fun key(gatewayId: String?, targetId: String?) = "pending.${gatewayId.orEmpty().lowercase()}.${targetId ?: "default"}"

        fun save(preferences: SharedPreferences, pending: PendingDelivery) {
            val row = JSONObject().put("id", pending.id).put("instance_id", pending.instanceId)
                .put("epoch", pending.epoch).put("thread_id", pending.threadId)
            preferences.edit().putString(key(pending.gatewayId, pending.targetId), row.toString()).apply()
        }

        fun load(preferences: SharedPreferences, gatewayId: String?, targetId: String?): PendingDelivery? =
            decode(preferences.getString(key(gatewayId, targetId), null), gatewayId, targetId)

        fun clear(preferences: SharedPreferences, gatewayId: String?, targetId: String?) {
            preferences.edit().remove(key(gatewayId, targetId)).apply()
        }

        fun decode(text: String?, gatewayId: String?, targetId: String?): PendingDelivery? {
            val row = runCatching { JSONObject(text ?: return null) }.getOrNull() ?: return null
            val id = (row.opt("id") as? String)?.takeIf(String::isNotEmpty) ?: return null
            val instance = row.opt("instance_id") as? String ?: return null
            val epoch = row.opt("epoch") as? String ?: return null
            val thread = row.opt("thread_id") as? String ?: return null
            return PendingDelivery(id, gatewayId, targetId, instance, epoch, thread)
        }

        /** The answer of `request.status` as the delivery line shows it. */
        fun statusText(result: JSONObject): String =
            if (result.opt("known") == true) "Zed knows this request (${result.opt("outcome") as? String ?: "unknown"}); native acceptance remains provisional."
            else "Request status is unknown. It was not resent."
    }
}
