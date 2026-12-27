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
    val steerTurnId: Int? = null,
) {
    companion object {
        private fun key(gatewayId: String?, targetId: String?) = "pending.${gatewayId.orEmpty().lowercase()}.${targetId ?: "default"}"

        fun save(preferences: SharedPreferences, pending: PendingDelivery) {
            val row = JSONObject().put("id", pending.id).put("instance_id", pending.instanceId)
                .put("epoch", pending.epoch).put("thread_id", pending.threadId)
            pending.steerTurnId?.let { row.put("steer_turn_id", it) }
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
            val steerTurn = if (row.has("steer_turn_id") && !row.isNull("steer_turn_id")) {
                val value = row.opt("steer_turn_id") as? Number ?: return null
                value.toInt().takeIf { it >= 0 } ?: return null
            } else null
            return PendingDelivery(id, gatewayId, targetId, instance, epoch, thread, steerTurn)
        }

        enum class SteerStatus { PENDING, STEERED, NOT_SENT, UNKNOWN }

        fun steerStatus(result: JSONObject): SteerStatus {
            if (result.opt("known") != true) return SteerStatus.UNKNOWN
            return when (result.optString("outcome")) {
                "pending" -> SteerStatus.PENDING
                "steered" -> SteerStatus.STEERED
                "not_sent" -> SteerStatus.NOT_SENT
                else -> SteerStatus.UNKNOWN
            }
        }

        /** The answer of `request.status` as the delivery line shows it. */
        fun statusText(result: JSONObject): String =
            if (result.opt("known") == true) "Zed получил прошлое сообщение (${result.opt("outcome") as? String ?: "unknown"})."
            else "Прошлое сообщение не дошло до Zed. Его можно отправить снова."
    }
}
