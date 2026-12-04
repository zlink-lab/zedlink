package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime

/** Route labels stored in `ConnectionProfile.route` (same strings as iOS `RouteKind`). */
object RouteKind {
    const val TAILSCALE = "Tailscale"
    const val WIREGUARD = "WireGuard"
    const val OTHER_VPN = "Other VPN"
    const val LOCAL = "Local HTTPS"
    const val CUSTOM = "Custom HTTPS"
    const val MESH = "Mesh (Yggdrasil)"
    val all = listOf(TAILSCALE, WIREGUARD, OTHER_VPN, LOCAL, CUSTOM, MESH)

    /**
     * The route an address clearly belongs to, or null when only the user can tell. Tailscale is
     * claimed only for 100.64.0.0/10, its IPv6 prefix and `*.ts.net`; private ranges and `.local`
     * names are the local network; 200::/7 is the Yggdrasil mesh.
     */
    fun detect(endpoint: String): String? {
        val rawHost = runCatching { URI(endpoint.trim()).host }.getOrNull() ?: return null
        val host = rawHost.lowercase().trim('[', ']')
        if (host.isEmpty()) return null
        if (host.endsWith(".ts.net")) return TAILSCALE
        if (':' in host) {
            if (isYggdrasil(host)) return MESH
            if (host.startsWith("fd7a:115c:a1e0:")) return TAILSCALE
            if (host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80:") || host == "::1") return LOCAL
            return null
        }
        val labels = host.split('.')
        val octets = labels.mapNotNull { it.toIntOrNull() }
        if (labels.size == 4 && octets.size == 4) {
            if (!octets.all { it in 0..255 }) return null
            val first = octets[0]; val second = octets[1]
            if (first == 100 && second in 64..127) return TAILSCALE
            if (first == 10 || first == 127 || (first == 172 && second in 16..31) ||
                (first == 192 && second == 168) || (first == 169 && second == 254)) return LOCAL
            return null
        }
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || '.' !in host) return LOCAL
        return null
    }

    /** Yggdrasil addresses and subnets: 200::/7, a first hextet of 0x0200–0x03ff. */
    fun isYggdrasil(rawHost: String): Boolean {
        val host = rawHost.lowercase().trim('[', ']')
        if (':' !in host || host.startsWith(":")) return false
        val first = host.split(':').first()
        if (first.length !in 1..4) return false
        val value = first.toIntOrNull(16) ?: return false
        return value in 0x0200..0x03ff
    }
}

// MARK: Workspaces (hosts, projects and thread history reported by desktop Zed)

data class WorkspaceHistoryThread(
    val id: String,
    val title: String?,
    val agent: String,
    /** Zed's own time; it also moves when Zed merely loads the thread. */
    val updatedAt: Instant?,
    val loaded: Boolean,
    /** When the gateway last saw a message; null on older gateways and for unseen threads. */
    val lastMessageAt: Instant? = null,
) {
    val activityAt: Instant? get() = lastMessageAt ?: updatedAt

    companion object {
        /** Never-sent drafts have no ACP session id; they cannot be opened remotely and are skipped. */
        fun decode(row: JSONObject): WorkspaceHistoryThread? {
            val id = (row.opt("thread_id") as? String)?.takeIf(String::isNotEmpty) ?: return null
            return WorkspaceHistoryThread(id, (row.opt("title") as? String)?.takeIf(String::isNotEmpty), agentName(row.opt("agent")),
                date(row.opt("updated_at") as? String), row.opt("loaded") as? Boolean ?: false,
                (row.opt("last_message_at") as? Number)?.let { ExtrasJson.instantOf(it.toDouble()) })
        }

        /** `agent` is a name or id string, or `{id, name}` from newer bridges. */
        fun agentName(value: Any?): String {
            if (value is String && value.isNotEmpty()) return value
            if (value is JSONObject) {
                (value.opt("name") as? String)?.takeIf(String::isNotEmpty)?.let { return it }
                (value.opt("id") as? String)?.takeIf(String::isNotEmpty)?.let { return it }
            }
            return "Agent"
        }

        fun date(text: String?): Instant? = text?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }
    }
}

data class WorkspaceProject(
    val id: String,
    val hostId: String,
    val paths: List<String>,
    val name: String,
    val open: Boolean,
    val threads: List<WorkspaceHistoryThread>,
    /** A Zed window still holds the project with its remote server lost (Disconnected overlay). */
    val disconnected: Boolean = false,
    /** When Zed tries again on its own; null once the automatic attempts stopped. */
    val reconnectAt: Instant? = null,
    /** A reconnect or open is in progress. */
    val opening: Boolean = false,
    val error: String? = null,
) {
    companion object {
        fun decode(row: JSONObject, hostId: String): WorkspaceProject? {
            val id = row.opt("project_id") as? String ?: return null
            val rawPaths = row.opt("paths") as? JSONArray ?: return null
            val paths = (0 until rawPaths.length()).mapNotNull { (rawPaths.opt(it) as? String)?.takeIf(String::isNotEmpty) }
            val rawName = row.opt("name") as? String ?: ""
            val threads = row.optJSONArray("threads").objectList().mapNotNull(WorkspaceHistoryThread::decode)
            return WorkspaceProject(id, hostId, paths, rawName.ifEmpty { paths.firstOrNull() ?: "Untitled project" },
                row.opt("open") as? Boolean ?: false, threads,
                disconnected = row.opt("disconnected") as? Boolean ?: false,
                reconnectAt = (row.opt("reconnect_at") as? Number)?.let { Instant.ofEpochSecond(it.toLong()) },
                opening = row.opt("opening") as? Boolean ?: false,
                error = (row.opt("error") as? String)?.takeIf(String::isNotEmpty))
        }
    }
}

data class WorkspaceHost(
    val id: String,
    val kind: String,
    val label: String,
    val detail: String?,
    val connected: Boolean,
    val projects: List<WorkspaceProject>,
) {
    val isSsh: Boolean get() = kind == "ssh"

    companion object {
        fun decode(row: JSONObject): WorkspaceHost? {
            val id = (row.opt("host_id") as? String)?.takeIf(String::isNotEmpty) ?: return null
            val projects = row.optJSONArray("projects").objectList().mapNotNull { WorkspaceProject.decode(it, id) }
            val label = (row.opt("label") as? String)?.takeIf(String::isNotEmpty) ?: id
            return WorkspaceHost(id, if (row.opt("kind") == "ssh") "ssh" else "local", label,
                (row.opt("detail") as? String)?.takeIf(String::isNotEmpty), row.opt("connected") as? Boolean ?: false, projects)
        }

        /** `workspace.list` → hosts. */
        fun list(result: JSONObject): List<WorkspaceHost> = result.optJSONArray("hosts").objectList().mapNotNull(::decode)
    }
}

/** The breadcrumb selection: a host, optionally narrowed to one of its workspaces. */
data class WorkspaceFilter(
    val hostId: String,
    val hostLabel: String,
    val projectId: String? = null,
    val projectName: String? = null,
) {
    val label: String get() = projectName?.let { "$hostLabel › $it" } ?: hostLabel

    /**
     * True when `thread` belongs to this host/workspace. Prefers the bridge's `project_id`, then
     * `workspace_paths`, then the workspace's history thread ids, then the project name.
     */
    fun matches(thread: NativeThread, hosts: List<WorkspaceHost>): Boolean {
        thread.hostId?.let { if (it != hostId) return false }
        val host = hosts.firstOrNull { it.id == hostId } ?: run {
            if (projectId != null && thread.projectId != null) return thread.projectId == projectId
            if (projectId == null && thread.hostId != null) return true
            return hosts.isEmpty()
        }
        if (projectId != null) {
            thread.projectId?.let { return it == projectId }
            val project = host.projects.firstOrNull { it.id == projectId } ?: return false
            return belongs(thread, project)
        }
        if (thread.hostId == hostId) return true
        thread.projectId?.let { id -> return host.projects.any { it.id == id } }
        return host.projects.any { belongs(thread, it) }
    }

    /** Narrows `hosts` to the selected host and workspace. */
    fun narrow(hosts: List<WorkspaceHost>): List<WorkspaceHost> = hosts.filter { it.id == hostId }.map { host ->
        if (projectId == null) host else host.copy(projects = host.projects.filter { it.id == projectId })
    }

    companion object {
        fun belongs(thread: NativeThread, project: WorkspaceProject): Boolean {
            if (thread.workspacePaths.isNotEmpty()) return thread.workspacePaths.toSet() == project.paths.toSet()
            if (project.threads.any { it.id == thread.id }) return true
            val name = thread.project ?: return false
            return name == project.name || project.paths.any { HostPath.lastComponent(it) == name }
        }
    }
}

/** A host/workspace pair a new session is created in. */
data class WorkspaceLocation(val host: WorkspaceHost, val project: WorkspaceProject) {
    val id: String get() = host.id + "\n" + project.id
}

/** A history thread with the project it belongs to, for the thread list. */
data class RecentHistoryThread(
    val thread: WorkspaceHistoryThread,
    val project: String,
    val host: String?,
    val hostId: String = "",
    val projectId: String = "",
    /** Always set (also for "This computer"), for the host badge on rows. */
    val hostLabel: String = "",
) {
    val id: String get() = thread.id
    val searchText: String get() = listOf(thread.title.orEmpty(), thread.agent, project, host.orEmpty()).joinToString(" ")
    fun meta(now: Instant = Instant.now()): String {
        val parts = mutableListOf(project)
        host?.let { parts += it }
        parts += thread.agent
        thread.activityAt?.let { parts += ExtrasFormat.ago(it, now) }
        return parts.joinToString(" · ")
    }

    companion object {
        /** Newest first, across every host and project. */
        fun recent(hosts: List<WorkspaceHost>): List<RecentHistoryThread> = hosts.flatMap { host ->
            host.projects.flatMap { project ->
                project.threads.map { RecentHistoryThread(it, project.name, if (host.isSsh) host.label else null, host.id, project.id, host.label) }
            }
        }.sortedByDescending { it.thread.activityAt ?: Instant.MIN }
    }
}

data class HostDirectoryEntry(val name: String, val isDirectory: Boolean)
data class HostDirectoryListing(val path: String, val entries: List<HostDirectoryEntry>)

/** One `host.directory` poll result. Callers repeat the request until `Ready`. */
sealed interface HostDirectoryState {
    data object Connecting : HostDirectoryState
    data object Loading : HostDirectoryState
    data class Ready(val listing: HostDirectoryListing) : HostDirectoryState
}

/** Path arithmetic for host folders. Hosts may be POSIX or Windows machines. */
object HostPath {
    private fun separatorFor(path: String) = if ('/' !in path && '\\' in path) "\\" else "/"
    private fun isDrive(path: String) = path.length == 2 && path.endsWith(":") && path[0].isLetter()
    private fun isDriveRoot(path: String) = path.length == 3 && path.endsWith(":\\") && path[0].isLetter()

    fun parent(path: String): String? {
        val separator = separatorFor(path)
        var trimmed = path
        if (trimmed.length > 1 && trimmed.endsWith(separator) && !isDriveRoot(trimmed)) trimmed = trimmed.dropLast(1)
        if (trimmed.isEmpty() || trimmed == "/" || trimmed == "~" || isDrive(trimmed) || isDriveRoot(trimmed)) return null
        val index = trimmed.lastIndexOf(separator)
        if (index < 0) return null
        val parent = trimmed.substring(0, index)
        if (parent.isEmpty()) return separator
        return if (isDrive(parent)) parent + "\\" else parent
    }

    fun child(path: String, name: String): String {
        val separator = separatorFor(path)
        return if (path.endsWith(separator)) path + name else path + separator + name
    }

    fun lastComponent(path: String): String = path.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: path
}

object SshCommand {
    /** Accepts `ssh user@host -p 2222` or just `user@host -p 2222`, like Zed's Connect SSH Server dialog. */
    fun normalized(text: String): String {
        val command = text.trim()
        if (command.isEmpty() || command == "ssh") return ""
        if (command.startsWith("ssh ") || command.startsWith("ssh\t")) return command
        return "ssh $command"
    }
}

/** A bare, bounded file name for prompt attachments and uploads. */
fun promptFileName(raw: String): String {
    var name = raw.filter { it.code >= 32 && it.code != 127 && it != '/' && it != '\\' }
    name = name.trimStart('.')
    while (name.toByteArray(Charsets.UTF_8).size > 120) name = name.drop(1)
    name = name.trimStart('.')
    return if (name.isBlank()) "attachment.txt" else name
}

internal fun JSONArray?.objectList(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
