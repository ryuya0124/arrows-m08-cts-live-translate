package net.ryuya_dev.ctslivetranslate.guard

import android.content.Context
import android.provider.Settings
import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.json.JSONObject

/** 設定アプリのプロセスだけが読み書きする、端末保護ストレージ上の直近の報告。 */
object GuardStatusStore {
    private const val MAX_PROCESSES = 16
    private const val UNKNOWN_BOOT = -1

    data class Report(
        val processName: String,
        val blocked: Boolean,
        val strikes: Int,
        val moduleVersion: Int,
        val resetEpoch: Long,
        val updatedAt: Long,
        val pid: Int,
        val hooksActive: Boolean,
        val bootCount: Int = UNKNOWN_BOOT,
    )

    data class Summary(
        val reports: List<Report> = emptyList(),
        val history: List<Report> = emptyList(),
        val systemReport: Report? = null,
    ) {
        val activeCount = reports.count { !it.blocked && it.hooksActive }
        val blockedProcesses = reports.filter { it.blocked }.map { it.processName }.sorted()
        val maxStrikes = reports.maxOfOrNull { it.strikes } ?: 0
    }

    internal fun preferences(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("guard_status", Context.MODE_PRIVATE)

    // 未取得と初期値の 0 は新しいリセット要求ではない。記録済みの世代を維持する。
    internal fun matchesResetEpoch(requested: Long?, saved: Long): Boolean =
        requested == null || requested == 0L || requested == saved

    internal fun bootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, UNKNOWN_BOOT)
    }.getOrDefault(UNKNOWN_BOOT)

    // 取得不能同士の一致や、起動世代のない旧形式の報告を稼働の根拠にしない。
    internal fun matchesBoot(current: Int, saved: Int): Boolean = current >= 0 && current == saved

    @Synchronized
    fun saveReport(context: Context, report: Report) {
        val prefs = preferences(context)
        val entry = JSONObject()
            .put("processName", report.processName)
            .put("blocked", report.blocked)
            .put("strikes", report.strikes)
            .put("moduleVersion", report.moduleVersion)
            .put("resetEpoch", report.resetEpoch)
            .put("updatedAt", report.updatedAt)
            .put("pid", report.pid)
            .put("hooksActive", report.hooksActive)
            .put("bootCount", report.bootCount)
        val editor = prefs.edit().putString(report.processName, entry.toString())
        if (TweaksConfig.isTargetProcess(report.processName)) {
            evictions(prefs.all, report.processName) { value ->
                runCatching { JSONObject(value as String).getLong("updatedAt") }.getOrDefault(Long.MIN_VALUE)
            }.forEach { editor.remove(it) }
        }
        check(editor.commit())
    }

    /** システム枠と更新対象を除き、件数超過時だけ既存の時刻を各 1 回読む。 */
    internal fun evictions(entries: Map<String, *>, incoming: String, timestamp: (Any?) -> Long): List<String> {
        if (entries.size < MAX_PROCESSES) return emptyList()
        val existing = entries.keys.count { it != incoming && TweaksConfig.isTargetProcess(it) }
        if (existing < MAX_PROCESSES) return emptyList()
        val candidates = entries.asSequence()
            .filter { it.key != incoming && TweaksConfig.isTargetProcess(it.key) }
            .map { it.key to timestamp(it.value) }
        if (existing == MAX_PROCESSES) return listOf(candidates.minBy { it.second }.first)
        // 旧形式などで複数件超過している場合も一度で上限に戻す。
        return candidates.sortedBy { it.second }.take(existing - MAX_PROCESSES + 1).map { it.first }.toList()
    }

    internal fun summary(context: Context, resetEpoch: Long?, isRunning: (Report) -> Boolean): Summary =
        summarize(preferences(context).all.values.mapNotNull(::decode), resetEpoch, bootCount(context), isRunning)

    internal fun summarize(
        reports: List<Report>,
        resetEpoch: Long?,
        currentBoot: Int,
        isRunning: (Report) -> Boolean,
    ): Summary {
        val current = mutableListOf<Report>()
        val history = mutableListOf<Report>()
        var system: Report? = null
        for (report in reports) {
            if (report.moduleVersion != BuildConfig.VERSION_CODE) continue
            if (report.processName == TweaksConfig.SYSTEM_SERVER_PACKAGE) {
                if (matchesBoot(currentBoot, report.bootCount)) system = report
                continue
            }
            if (!TweaksConfig.isTargetProcess(report.processName) ||
                !matchesResetEpoch(resetEpoch, report.resetEpoch)
            ) continue
            if (report.pid > 0 && isRunning(report) &&
                (currentBoot < 0 || report.bootCount < 0 || matchesBoot(currentBoot, report.bootCount))
            ) {
                current.add(report)
            } else if (report.blocked || report.strikes > 0) {
                history.add(report)
            }
        }
        return Summary(current, history.sortedByDescending { it.updatedAt }, system)
    }

    private fun decode(value: Any?): Report? = runCatching {
        val entry = JSONObject(value as String)
        Report(
            entry.getString("processName"),
            entry.getBoolean("blocked"),
            entry.getInt("strikes"),
            entry.getInt("moduleVersion"),
            entry.getLong("resetEpoch"),
            entry.getLong("updatedAt"),
            entry.getInt("pid"),
            entry.getBoolean("hooksActive"),
            entry.optInt("bootCount", UNKNOWN_BOOT),
        )
    }.getOrNull()
}
