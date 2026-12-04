package dev.zedlink.app

import java.net.URI
import java.util.UUID

/** Safe request metadata only; never includes the URL, body, token or one-use code. */
class GatewayTimeoutException(val operation: String, val phase: String, val resultMayBeUnknown: Boolean) :
    java.net.SocketTimeoutException("Gateway timed out")

/** No credentials or pairing code are retained by these diagnostics. */
fun connectionFailure(error: Throwable): String = when (error) {
    is GatewayTimeoutException -> {
        val stage = if (error.phase == "connect") "while connecting" else if (error.phase == "send") "while sending the request" else "while waiting for the response"
        when (error.operation) {
            "discovery" -> "HTTPS gateway check timed out $stage. No pairing request was sent. Open the same HTTPS address in Chrome or Termux and check the VPN route and gateway port."
            "pairing" -> if (error.resultMayBeUnknown)
                "Pairing timed out $stage after submission began. The result may be unknown; check paired devices on the host before creating a fresh pairing code. Do not retry automatically."
                else "Pairing connection timed out $stage. No pairing request was sent. Check the private route and gateway service."
            else -> "Gateway request timed out $stage. Check the private route and gateway service. Check any pending operation before retrying."
        }
    }
    is javax.net.ssl.SSLException -> "HTTPS identity could not be verified. Check the hostname and certificate."
    is java.net.UnknownHostException -> "Hostname lookup failed. Check the saved address and VPN DNS route."
    is java.net.SocketTimeoutException -> "Gateway connection timed out. Check the private route, HTTPS address and gateway port."
    is java.net.ConnectException -> "Gateway cannot be reached. Check the private route and gateway service."
    else -> error.message ?: "Connection failed."
}

object ConnectionLinks {
    fun endpoint(value: String): URI {
        val uri = URI(value.trim())
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            (uri.path.isNullOrEmpty() || uri.path == "/") && (uri.port == -1 || uri.port in 1..65535)) {
            "Use the gateway's HTTPS address without credentials, query, fragment or a path prefix."
        }
        return uri
    }
    /** Shared text that is a pairing link (not just any text shared into ZLink). */
    fun looksLikePairing(value: String): Boolean = runCatching { parse(value) }.isSuccess || InviteBundles.parse(value) != null

    fun parse(value: String): Pair<ConnectionProfile, String?> {
        require(value.length <= 4096) { "Pairing link is too long." }
        val uri = URI(value.trim())
        val appLink = uri.scheme == "zedlink"
        if (appLink) require(uri.host == "pair" && uri.rawUserInfo == null && uri.port == -1 &&
            uri.rawFragment == null && uri.path.isNullOrEmpty()) { "Use a ZedLink pairing link." }
        val rows = (if (appLink) uri.rawQuery else uri.rawFragment).orEmpty().split('&').map {
            val parts = it.split('=', limit = 2)
            require(parts.size == 2) { "Pairing link is incomplete." }
            java.net.URLDecoder.decode(parts[0], "UTF-8") to java.net.URLDecoder.decode(parts[1], "UTF-8")
        }
        require(rows.map { it.first }.distinct().size == rows.size) { "Pairing link contains duplicate fields." }
        val allFields = rows.toMap()
        val address = if (appLink) requireNotNull(allFields["endpoint"]) { "Pairing address is missing." } else value.trim().substringBefore('#')
        val fields = if (appLink) allFields - "endpoint" else allFields
        val withCode = fields.keys.containsAll(setOf("v", "gateway", "pair")) && (fields.keys - setOf("v", "gateway", "pair", "name", "mesh")).isEmpty()
        require(fields.keys == setOf("gateway") || withCode) { "Use the workstation's ZedLink pairing link." }
        val gateway = fields.getValue("gateway").lowercase()
        require(UUID.fromString(gateway).toString() == gateway) { "Pairing link has an invalid gateway identity." }
        val code = fields["pair"]
        require(code == null || fields["v"] == "1" && code.length == 10 && code.all { it in '0'..'9' }) { "Pairing link has an invalid code or version." }
        endpoint(address)
        val mesh = fields["mesh"]?.trim()?.takeIf { it.isNotEmpty() }
        if (mesh != null) runCatching { endpoint(mesh) }.getOrElse { throw IllegalArgumentException("Pairing link has an invalid mesh address.") }
        val name = fields["name"]?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: "Desktop"
        return ConnectionProfile(name, address.trimEnd('/'), gateway, meshEndpoint = mesh?.trimEnd('/')) to code
    }

    private fun encode(value: String): String = value.toByteArray(Charsets.UTF_8).joinToString("") { byte ->
        val char = (byte.toInt() and 255).toChar()
        if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char in "-._~") char.toString() else "%%%02X".format(byte.toInt() and 255)
    }

    /**
     * The link another phone scans to pair with a one-time code from this phone's invite:
     * `https://<endpoint>/#v=1&gateway=<id>&pair=<code>&name=…&mesh=…` (same as the iOS app).
     */
    fun invite(profile: ConnectionProfile, code: String): String {
        val address = endpoint(profile.endpoint).toString().trimEnd('/') + "/"
        val fields = mutableListOf("v=1", "gateway=${encode(profile.gatewayId)}", "pair=${encode(code)}")
        profile.name.trim().take(64).takeIf { it.isNotEmpty() }?.let { fields += "name=${encode(it)}" }
        profile.meshEndpoint?.trim()?.takeIf { it.isNotEmpty() && it != profile.endpoint && runCatching { endpoint(it) }.isSuccess }
            ?.let { fields += "mesh=${encode(it)}" }
        return address + "#" + fields.joinToString("&")
    }
}

/**
 * Several gateways and their addresses in one QR code (same as the iOS app):
 * `zedlink://invite?d=<base64url JSON>`, JSON `{"v":1,"g":[{"id":…,"code":…,"c":[{"n":…,"e":…,"m":…}]}]}`.
 * Each gateway has its own one-time code; the new phone pairs with each and saves every address.
 */
object InviteBundles {
    data class Connection(val name: String, val endpoint: String, val mesh: String = "")
    data class Gateway(val id: String, val code: String, val connections: List<Connection>)

    const val Prefix = "zedlink://invite?d="
    private const val MaxGateways = 16
    private const val MaxConnections = 16

    fun link(gateways: List<Gateway>): String {
        val root = org.json.JSONObject().put("v", 1).put("g", org.json.JSONArray(gateways.map { gateway ->
            org.json.JSONObject().put("id", gateway.id).put("code", gateway.code).put("c", org.json.JSONArray(gateway.connections.map {
                org.json.JSONObject().put("n", it.name).put("e", it.endpoint).apply { if (it.mesh.isNotEmpty()) put("m", it.mesh) }
            }))
        }))
        return Prefix + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(root.toString().toByteArray(Charsets.UTF_8))
    }

    fun parse(value: String): List<Gateway>? = runCatching {
        val text = value.trim()
        require(text.length <= 8192 && text.startsWith(Prefix))
        val encoded = text.removePrefix(Prefix)
        require(encoded.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
        val root = org.json.JSONObject(String(java.util.Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8))
        require(root.optInt("v") == 1)
        val rows = root.getJSONArray("g")
        require(rows.length() in 1..MaxGateways)
        val gateways = mutableListOf<Gateway>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val id = row.getString("id").lowercase()
            require(UUID.fromString(id).toString() == id && gateways.none { it.id == id })
            val code = row.getString("code")
            require(code.length == 10 && code.all { it in '0'..'9' })
            val items = row.getJSONArray("c")
            require(items.length() in 1..MaxConnections)
            val connections = (0 until items.length()).map { position ->
                val item = items.getJSONObject(position)
                val endpoint = item.getString("e")
                ConnectionLinks.endpoint(endpoint)
                val mesh = item.optString("m", "")
                if (mesh.isNotEmpty()) ConnectionLinks.endpoint(mesh)
                Connection(item.optString("n", "").trim().take(64).ifEmpty { "Desktop" }, endpoint, mesh)
            }
            gateways += Gateway(id, code, connections)
        }
        gateways.toList()
    }.getOrNull()

    /** The profiles the new phone saves for `gateway`. */
    fun profiles(gateway: Gateway): List<ConnectionProfile> = gateway.connections.map {
        ConnectionProfile(it.name, it.endpoint.trimEnd('/'), gateway.id, meshEndpoint = it.mesh.trimEnd('/').takeIf(String::isNotEmpty))
    }
}

object ConnectionProfiles {
    fun profileForSave(profile: ConnectionProfile, profiles: List<ConnectionProfile>): ConnectionProfile {
        val existing = profiles.firstOrNull { it.id == profile.id ||
            (it.gatewayId.equals(profile.gatewayId, true) && it.endpoint.trimEnd('/').equals(profile.endpoint.trimEnd('/'), true)) }
        return profile.copy(id = existing?.id ?: profile.id)
    }
}

/** Persisted conversation drafts belong to a gateway and workspace, across route/epoch changes. */
fun draftStorageKey(gateway: String?, target: String?, thread: String?): String? {
    if (gateway.isNullOrBlank() || target.isNullOrBlank() || thread.isNullOrBlank()) return null
    val fields = listOf(gateway.lowercase(), target, thread)
    val material = fields.joinToString("") { "${it.length}:$it" }
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
    return "draft.v2." + digest.joinToString("") { "%02x".format(it.toInt() and 255) }
}
