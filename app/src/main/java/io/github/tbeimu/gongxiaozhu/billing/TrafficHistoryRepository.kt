package io.github.tbeimu.gongxiaozhu.billing

import io.github.tbeimu.gongxiaozhu.data.VaultCipher
import io.github.tbeimu.gongxiaozhu.data.VaultStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
private data class TrafficArchive(val schema: Int, val accounts: Map<String, List<TrafficPoint>>)

data class TrafficHistory(val owner: String, val points: List<TrafficPoint> = emptyList(), val warning: String? = null)

/** One monitor for the entire read/merge/write and for retirement of account identities. */
class TrafficHistoryRepository(private val store: VaultStore, private val cipher: VaultCipher,
    private val clock: () -> Long = System::currentTimeMillis) {
    private var owners: Set<String>? = null
    private val failedWrites = mutableSetOf<String>()

    @Synchronized
    fun retain(ids: Set<String>) {
        owners = ids.toSet()
        failedWrites.retainAll(ids)
        try {
            if (ids.isEmpty()) { store.clear(); cipher.clearKey(); return }
            val all = read()
            val kept = trim(all, clock())
            if (kept != all) write(kept) { true }
        } catch (_: Exception) {
            // Remain fail-closed. Unreadable files never become input for a replacement account.
            failedWrites.addAll(ids)
        }
    }

    @Synchronized
    fun history(id: String, point: TrafficPoint? = null, current: () -> Boolean = { true }): TrafficHistory? {
        if (!current() || owners?.contains(id) == false) return null
        val all = try { read() } catch (_: Exception) { return TrafficHistory(id, warning = "流量记录无法读取") }
        val now = clock()
        val kept = trim(all, now)
        val before = kept[id].orEmpty()
        val next = if (point == null) before else mergeTraffic(before, point, now)
        val updated = if (next == before) kept else kept + (id to next)
        if (updated != all) {
            try {
                if (!write(updated, current)) return null
                if (next != before) failedWrites.remove(id)
            } catch (_: Exception) { failedWrites.add(id); return TrafficHistory(id, before, "流量记录未能保存") }
        }
        if (!current()) return null
        return TrafficHistory(id, next, if (id in failedWrites) "流量记录未能保存" else null)
    }

    private fun trim(all: Map<String, List<TrafficPoint>>, now: Long): Map<String, List<TrafficPoint>> {
        return all.filterKeys { owners?.contains(it) != false }.mapValues { (_, list) ->
            // A wall-clock rollback may hide future points, but must not erase a newer reading.
            if ((list.lastOrNull()?.at ?: 0L) > now) list else trimTraffic(list, now)
        }.filterValues { it.isNotEmpty() }
    }

    private fun read(): Map<String, List<TrafficPoint>> {
        val bytes = store.read() ?: return emptyMap()
        require(bytes.size <= 1024 * 1024)
        val plain = cipher.decrypt(bytes)
        try {
            val archive = Json.decodeFromString<TrafficArchive>(plain.decodeToString(throwOnInvalidSequence = true))
            require(archive.schema in 1..2)
            for ((id, list) in archive.accounts) {
                require(id.length in 1..128 && id.none(Char::isISOControl) && list.size <= (if (archive.schema == 1) 30 else MAX_RECENT + 30))
                require(list.zipWithNext().all { (first, second) -> first.at < second.at && (archive.schema == 2 || first.day < second.day) })
                require(list.all {
                    val available = it.available?.let { value -> BillingMetric(value, it.unit) }
                    val parsed = trafficPoint(BillingMetric(it.value, it.unit), it.at, available)
                    parsed?.day == it.day && parsed.available == it.available
                })
            }
            return archive.accounts
        } finally { plain.fill(0) }
    }

    private fun write(all: Map<String, List<TrafficPoint>>, current: () -> Boolean): Boolean {
        if (!current()) return false
        if (all.isEmpty()) { store.clear(); return true }
        val plain = Json.encodeToString(TrafficArchive(2, all)).encodeToByteArray()
        try {
            require(plain.size <= 1024 * 1024 - 32)
            val envelope = cipher.encrypt(plain)
            if (!current()) return false
            store.write(envelope)
            return true
        } finally { plain.fill(0) }
    }
}
