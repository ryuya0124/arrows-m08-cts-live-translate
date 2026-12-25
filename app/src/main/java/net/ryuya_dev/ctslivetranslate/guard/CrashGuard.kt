package net.ryuya_dev.ctslivetranslate.guard

import android.os.Build
import android.os.Process
import android.system.Os
import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Properties
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import net.ryuya_dev.ctslivetranslate.BuildConfig

/** Google アプリの各プロセスが安定稼働までに終了した回数を個別に記録する。 */
object CrashGuard {
    const val MAX_STRIKES = CrashGuardPolicy.DEFAULT_MAX_STRIKES
    const val GUARD_DIR_NAME = "ctslivetranslate_guard"
    private const val SIGNATURE_KEY = "hostSignature"
    private val fileAccess = ReentrantLock()

    data class Attempt(
        val file: File,
        val hostSignature: String,
        val resetEpoch: Long,
        val strikes: Int,
        val blocked: Boolean,
    )

    private val processId by lazy {
        runCatching { "${Process.myPid()}-${Process.getStartElapsedRealtime()}" }
            .getOrElse { UUID.randomUUID().toString() }
    }

    fun appFile(deviceProtectedDataDir: String, processName: String): File {
        require(deviceProtectedDataDir.isNotBlank())
        val directory = File(deviceProtectedDataDir, "files/$GUARD_DIR_NAME")
        val sanitizedProcess = processName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(directory, "crash_guard_$sanitizedProcess.properties")
    }

    fun hostSignature(apkPath: String, splitSourceDirs: List<String>): String = buildString {
        append(Build.FINGERPRINT).append('|').append(Build.VERSION.SDK_INT)
        for (path in listOf(apkPath) + splitSourceDirs.sorted()) {
            val apk = File(path)
            append('|').append(path).append(':').append(apk.length()).append(':').append(apk.lastModified())
        }
    }

    fun beginAttempt(file: File, hostSignature: String, resetEpoch: Long?): Attempt =
        beginAttempt(file, hostSignature, resetEpoch, moduleVersion = BuildConfig.VERSION_CODE)

    /** 同一プロセス内の連続リロードは起動失敗として重複計上しない。 */
    internal fun beginAttempt(
        file: File,
        hostSignature: String,
        resetEpoch: Long?,
        moduleVersion: Int = BuildConfig.VERSION_CODE,
        nowMs: Long = System.currentTimeMillis(),
        currentProcessId: String = processId,
    ): Attempt = withFileLock(file) { kitState, savedProcessId ->
        // 設定サービスが一時的に利用できなくても、手動リセットと誤認しない。
        val epoch = resetEpoch ?: kitState.resetEpoch
        val sameScope = kitState.moduleVersion == moduleVersion && kitState.scopeSignature == hostSignature &&
            GuardStatusStore.matchesResetEpoch(resetEpoch, kitState.resetEpoch)
        val inProgress = sameScope && kitState.strikes > 0 && savedProcessId == currentProcessId
        if (inProgress) {
            return@withFileLock Attempt(file, hostSignature, kitState.resetEpoch, kitState.strikes, blocked = false)
        }

        val (allowed, next) = CrashGuardPolicy.evaluateBegin(
            current = kitState,
            moduleVersion = moduleVersion,
            scopeSignature = hostSignature,
            resetEpoch = epoch,
            nowMs = nowMs,
            maxStrikes = MAX_STRIKES,
        )
        if (allowed) writeAttempt(file, next, currentProcessId)
        Attempt(file, hostSignature, next.resetEpoch, next.strikes, blocked = !allowed)
    }

    fun markHealthy(attempt: Attempt): Boolean =
        markHealthy(attempt, moduleVersion = BuildConfig.VERSION_CODE)

    /** 古いプロセスの遅延タスクで新しい試行の状態を上書きしない。 */
    internal fun markHealthy(
        attempt: Attempt,
        moduleVersion: Int = BuildConfig.VERSION_CODE,
        currentProcessId: String = processId,
    ): Boolean = withFileLock(attempt.file) { kitState, savedProcessId ->
        if (attempt.blocked || kitState.moduleVersion != moduleVersion ||
            kitState.scopeSignature != attempt.hostSignature || kitState.resetEpoch != attempt.resetEpoch ||
            savedProcessId != currentProcessId || kitState.strikes != attempt.strikes
        ) return@withFileLock false

        val healthy = CrashGuardPolicy.evaluateHealthy(moduleVersion, attempt.hostSignature, attempt.resetEpoch)
        CrashGuardStorage.write(attempt.file, healthy, signatureKey = SIGNATURE_KEY)
    }

    // 本体はリネームで置き換わるため、固定の別ファイルで読み取りから保存までを排他する。
    private fun <T> withFileLock(file: File, operation: (CrashGuardState, String?) -> T): T = fileAccess.withLock {
        val directory = requireNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        RandomAccessFile(File(directory, "${file.name}.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use {
                val (state, process) = readAttempt(file)
                operation(state, process)
            }
        }
    }

    // 状態とプロセス識別子を同じ読み込みで取得する。入出力エラーは破損とみなさず呼び出し元へ返す。
    private fun readAttempt(file: File): Pair<CrashGuardState, String?> {
        if (!file.exists()) return CrashGuardState() to null
        return try {
            val data = Properties().apply { file.inputStream().use { load(it) } }
            val lastAttempt = data.getProperty("lastAttemptAtMs")?.toLong() ?: 0L
            val signature = data.getProperty(SIGNATURE_KEY) ?: data.getProperty("scopeSignature")
                ?: data.getProperty("fingerprint")
            val state = CrashGuardState(
                moduleVersion = requireNotNull(data.getProperty("moduleVersion")).toInt(),
                scopeSignature = requireNotNull(signature),
                strikes = requireNotNull(data.getProperty("strikes")).toInt(),
                disabled = data.getProperty("disabled")?.toBooleanStrict() ?: false,
                resetEpoch = data.getProperty("resetEpoch")?.toLong() ?: 0L,
                lastAttemptAtMs = lastAttempt,
                windowStartAtMs = data.getProperty("windowStartAtMs")?.toLong() ?: lastAttempt,
            )
            require(state.strikes in 0..MAX_STRIKES && state.resetEpoch >= 0L)
            state to data.getProperty("processId")
        } catch (_: IllegalArgumentException) {
            // 旧形式で省略可能な項目は上で補い、不正な形式だけを初期化する。
            check(file.delete() || !file.exists())
            CrashGuardState() to null
        }
    }

    // 試行中だけ必要なプロセス識別子を、共通の保護状態と一度に保存する。
    private fun writeAttempt(file: File, state: CrashGuardState, currentProcessId: String) {
        val data = Properties().apply {
            setProperty("moduleVersion", state.moduleVersion.toString())
            setProperty(SIGNATURE_KEY, state.scopeSignature)
            setProperty("strikes", state.strikes.toString())
            setProperty("disabled", state.disabled.toString())
            setProperty("resetEpoch", state.resetEpoch.toString())
            setProperty("lastAttemptAtMs", state.lastAttemptAtMs.toString())
            setProperty("windowStartAtMs", state.windowStartAtMs.toString())
            setProperty("processId", currentProcessId)
        }
        val temp = File.createTempFile(file.name, ".tmp", requireNotNull(file.parentFile))
        try {
            FileOutputStream(temp).use { stream ->
                data.store(stream, null)
                stream.flush()
                stream.fd.sync()
            }
            runCatching { Os.rename(temp.path, file.path) }.getOrElse { check(temp.renameTo(file)) }
        } finally {
            temp.delete()
        }
    }
}
