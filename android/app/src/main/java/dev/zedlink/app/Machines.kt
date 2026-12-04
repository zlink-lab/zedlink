package dev.zedlink.app

import java.time.Duration
import java.time.Instant
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

// `metrics.hosts` / `metrics.history`: load of the gateway computer and of Zed's SSH hosts.
// The gateway samples once a minute and keeps 30 days; the phone only reads.

data class MachineDisk(
    val mount: String,
    val total: Double,
    val used: Double,
    val available: Double,
) {
    val id: String get() = mount

    /** As `df` counts it: space reserved for root is neither used nor available. */
    val usedPercent: Double get() = if (used + available > 0) used * 100 / (used + available) else 0.0

    companion object {
        fun parse(row: JSONObject): MachineDisk? {
            val mount = row.opt("mount") as? String ?: return null
            val total = ExtrasJson.number(row.opt("total")) ?: return null
            if (total <= 0) return null
            val used = ExtrasJson.number(row.opt("used")) ?: 0.0
            val available = ExtrasJson.number(row.opt("available")) ?: maxOf(0.0, total - used)
            return MachineDisk(mount, total, used, available)
        }
    }
}

data class Machine(
    val gatewayId: String,
    var connectionName: String,
    val hostId: String,
    val isLocal: Boolean,
    val label: String,
    /** Why the last attempt to read the host failed (`SSH_FAILED`, `TIMEOUT`, …). */
    val error: String?,
    val sampledAt: Instant?,
    val cpuPercent: Double?,
    val load1: Double?,
    val cpus: Int,
    val memUsed: Double,
    val memTotal: Double,
    val swapUsed: Double,
    val swapTotal: Double,
    val disks: List<MachineDisk>,
) {
    val id: String get() = gatewayId.lowercase() + "\n" + hostId

    val memPercent: Double? get() = if (memTotal > 0) memUsed * 100 / memTotal else null
    val swapPercent: Double? get() = if (swapTotal > 0) swapUsed * 100 / swapTotal else null

    /** The disk shown on the dashboard: one that is nearly full, else the system disk. */
    val mainDisk: MachineDisk?
        get() {
            val fullest = disks.maxByOrNull { it.usedPercent }
            if (fullest != null && fullest.usedPercent >= 90) return fullest
            return disks.firstOrNull()
        }

    fun isStale(now: Instant = Instant.now()): Boolean {
        val sampledAt = sampledAt ?: return true
        return Duration.between(sampledAt, now) > STALE_AFTER
    }

    val errorLabel: String?
        get() = when (error ?: "") {
            "" -> null
            "SSH_FAILED" -> "SSH не подключается без пароля"
            "TIMEOUT" -> "не отвечает"
            "UNSUPPORTED_HOST" -> "не удалось прочитать (нужен Linux)"
            else -> error
        }

    companion object {
        /** Samples come every minute; older than this means the host is not being read. */
        val STALE_AFTER: Duration = Duration.ofMinutes(5)

        fun parse(row: JSONObject, gatewayId: String, connectionName: String): Machine? {
            val hostId = row.opt("host_id") as? String
            if (hostId.isNullOrEmpty()) return null
            return Machine(
                gatewayId = gatewayId,
                connectionName = connectionName,
                hostId = hostId,
                isLocal = row.opt("kind") as? String == "local",
                label = (row.opt("label") as? String)?.takeIf { it.isNotEmpty() } ?: hostId,
                error = row.opt("error") as? String,
                sampledAt = ExtrasJson.instant(row.opt("sampled_at")),
                cpuPercent = ExtrasJson.number(row.opt("cpu_percent")),
                load1 = ExtrasJson.number(row.opt("load1")),
                cpus = ExtrasJson.int(row.opt("cpus")) ?: 0,
                memUsed = ExtrasJson.number(row.opt("mem_used")) ?: 0.0,
                memTotal = ExtrasJson.number(row.opt("mem_total")) ?: 0.0,
                swapUsed = ExtrasJson.number(row.opt("swap_used")) ?: 0.0,
                swapTotal = ExtrasJson.number(row.opt("swap_total")) ?: 0.0,
                disks = machineJsonObjects(row.opt("disks")).mapNotNull { MachineDisk.parse(it) },
            )
        }
    }
}

data class MachinePoint(
    val at: Instant,
    val cpu: Double?,
    val cpuMax: Double?,
    val load1: Double?,
    val mem: Double?,
    val memMax: Double?,
    val swap: Double?,
    val swapMax: Double?,
    val diskAvailable: Double?,
    val diskTotal: Double?,
) {
    val id: Instant get() = at

    companion object {
        fun parse(row: JSONObject): MachinePoint? {
            val at = ExtrasJson.instant(row.opt("at")) ?: return null
            return MachinePoint(
                at = at,
                cpu = ExtrasJson.number(row.opt("cpu")),
                cpuMax = ExtrasJson.number(row.opt("cpu_max")),
                load1 = ExtrasJson.number(row.opt("load1")),
                mem = ExtrasJson.number(row.opt("mem")),
                memMax = ExtrasJson.number(row.opt("mem_max")),
                swap = ExtrasJson.number(row.opt("swap")),
                swapMax = ExtrasJson.number(row.opt("swap_max")),
                diskAvailable = ExtrasJson.number(row.opt("disk_available")),
                diskTotal = ExtrasJson.number(row.opt("disk_total")),
            )
        }
    }
}

/** One drawn value; a new `segment` starts after a pause in the samples, so the line breaks there. */
data class MachineChartValue(val at: Instant, val value: Double, val segment: Int) {
    val id: Instant get() = at

    companion object {
        /** `bucket` in seconds. */
        fun series(points: List<MachinePoint>, bucket: Double, value: (MachinePoint) -> Double?): List<MachineChartValue> {
            val result = mutableListOf<MachineChartValue>()
            var segment = 0
            var previous: Instant? = null
            for (point in points) {
                val number = value(point) ?: continue
                if (previous != null && seconds(previous, point.at) > maxOf(bucket, 60.0) * 2.5) segment += 1
                previous = point.at
                result.add(MachineChartValue(point.at, number, segment))
            }
            return result
        }

        private fun seconds(from: Instant, to: Instant): Double = Duration.between(from, to).toNanos() / 1e9
    }
}

data class MachineHistory(
    /** Seconds per point. */
    val bucket: Double,
    val points: List<MachinePoint>,
) {
    companion object {
        fun parse(result: JSONObject): MachineHistory = MachineHistory(
            bucket = ExtrasJson.number(result.opt("bucket_seconds")) ?: 60.0,
            points = machineJsonObjects(result.opt("points")).mapNotNull { MachinePoint.parse(it) }.sortedBy { it.at },
        )
    }
}

object MachineFormat {
    /** "3,4 ГБ", "120 ГБ", "1,8 ТБ" (binary units, as `df -h`). */
    fun bytes(value: Double): String {
        val units = listOf("Б", "КБ", "МБ", "ГБ", "ТБ", "ПБ")
        var amount = maxOf(0.0, value)
        var unit = 0
        while (amount >= 1024 && unit < units.size - 1) { amount /= 1024; unit += 1 }
        val digits = if (amount < 10 && unit > 0) 1 else 0
        val text = String.format(Locale.ROOT, "%.${digits}f", amount).replace(".", ",")
        return "$text ${units[unit]}"
    }
}

/** The objects of a JSON array; anything else (missing, null, not an array) is empty. */
private fun machineJsonObjects(value: Any?): List<JSONObject> {
    val array = value as? JSONArray ?: return emptyList()
    return (0 until array.length()).mapNotNull { array.opt(it) as? JSONObject }
}
