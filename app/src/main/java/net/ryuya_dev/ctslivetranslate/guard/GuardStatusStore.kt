package net.ryuya_dev.ctslivetranslate.guard

import android.content.Context
import android.os.SystemClock
import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.json.JSONObject

/** 設定アプリのプロセスだけが読み書きする、端末保護ストレージ上の直近の報告。 */
object GuardStatusStore {
    private const val MAX_PROCESSES = 16

    data class Report(
        val processName: String,
        val blocked: Boolean,
        val strikes: Int,
        val moduleVersion: Int,
        val resetEpoch: Long,
        val updatedAt: Long,
        val pid: Int,
        val hooksActive: Boolean,
    )

    data class Summary(val reports: List<Report>, val systemReport: Report?) {
        val hasReports = reports.isNotEmpty()
        val blockedProcesses = reports.filter { it.blocked }.map { it.processName }.sorted()
        val maxStrikes = reports.maxOfOrNull { it.strikes } ?: 0
    }

    internal fun preferences(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("guard_status", Context.MODE_PRIVATE)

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
        val editor = prefs.edit().putString(report.processName, entry.toString())
        prefs.all.filterKeys { it != report.processName && TweaksConfig.isTargetProcess(it) }.entries
            .sortedByDescending { decode(it.value)?.updatedAt ?: 0L }
            .drop(if (TweaksConfig.isTargetProcess(report.processName)) MAX_PROCESSES - 1 else MAX_PROCESSES)
            .forEach { editor.remove(it.key) }
        check(editor.commit())
    }

    fun summary(context: Context, resetEpoch: Long?): Summary {
        val current = preferences(context).all.values.mapNotNull(::decode)
            .filter { it.moduleVersion == BuildConfig.VERSION_CODE }
        // システムの稼働報告は Google アプリの保護リセットとは独立して扱う。
        val bootTime = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return Summary(
            current.filter {
                TweaksConfig.isTargetProcess(it.processName) && (resetEpoch == null || it.resetEpoch == resetEpoch)
            },
            current.firstOrNull { it.processName == TweaksConfig.SYSTEM_SERVER_PACKAGE && it.updatedAt >= bootTime },
        )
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
        )
    }.getOrNull()
}
