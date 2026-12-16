package net.ryuya_dev.ctslivetranslate.guard

import android.os.Build
import android.os.Process
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Properties
import net.ryuya_dev.ctslivetranslate.BuildConfig

/** Google アプリの各プロセスが安定稼働までに終了した回数を個別に記録する。 */
object CrashGuard {
    const val MAX_STRIKES = 3
    const val GUARD_DIR_NAME = "ctslivetranslate_guard"

    data class Attempt(
        val file: File,
        val hostSignature: String,
        val resetEpoch: Long,
        val strikes: Int,
        val blocked: Boolean,
    )

    private val processId = "${Process.myPid()}-${Process.getStartElapsedRealtime()}"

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

    /** 同一プロセス内の連続リロードは起動失敗として重複計上しない。 */
    fun beginAttempt(file: File, hostSignature: String, resetEpoch: Long?): Attempt =
        withFileLock(file) { state ->
            // 設定サービスが一時的に利用できなくても、手動リセットと誤認しない。
            val epoch = resetEpoch ?: state.getProperty("resetEpoch")?.toLongOrNull() ?: 0L
            val matches = state.matches(hostSignature, epoch)
            val previous = if (matches) state.strikes() else 0
            val inProgress = matches && previous > 0 && state.getProperty("processId") == processId
            val blocked = previous >= MAX_STRIKES && !inProgress
            val strikes = if (inProgress || blocked) previous else previous + 1
            if (!blocked) {
                state.setProperty("moduleVersion", BuildConfig.VERSION_CODE.toString())
                state.setProperty("hostSignature", hostSignature)
                state.setProperty("resetEpoch", epoch.toString())
                state.setProperty("processId", processId)
                state.setProperty("strikes", strikes.toString())
                writeAtomically(file, state)
            }
            Attempt(file, hostSignature, epoch, strikes, blocked)
        }

    /** 古いプロセスの遅延タスクで新しい試行の状態を上書きしない。 */
    fun markHealthy(attempt: Attempt): Boolean = withFileLock(attempt.file) { state ->
        if (attempt.blocked || !state.matches(attempt.hostSignature, attempt.resetEpoch) ||
            state.getProperty("processId") != processId || state.strikes() != attempt.strikes
        ) return@withFileLock false
        state.setProperty("strikes", "0")
        writeAtomically(attempt.file, state)
        true
    }

    private fun Properties.matches(signature: String, epoch: Long): Boolean =
        getProperty("moduleVersion") == BuildConfig.VERSION_CODE.toString() &&
            getProperty("hostSignature") == signature && getProperty("resetEpoch") == epoch.toString()

    private fun Properties.strikes() =
        getProperty("strikes")?.toIntOrNull()?.coerceIn(0, MAX_STRIKES) ?: 0

    // 本体はリネームで置き換わるため、固定の別ファイルで読み取りから保存までを排他する。
    private fun <T> withFileLock(file: File, operation: (Properties) -> T): T {
        val directory = requireNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        return RandomAccessFile(File(directory, "${file.name}.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use {
                val state = Properties()
                if (file.isFile) file.inputStream().use { state.load(it) }
                operation(state)
            }
        }
    }

    private fun writeAtomically(file: File, state: Properties) {
        val temp = File.createTempFile(file.name, ".tmp", requireNotNull(file.parentFile))
        try {
            FileOutputStream(temp).use { stream ->
                state.store(stream, null)
                stream.flush()
                stream.fd.sync()
            }
            Os.rename(temp.path, file.path)
        } finally {
            temp.delete()
        }
    }
}
