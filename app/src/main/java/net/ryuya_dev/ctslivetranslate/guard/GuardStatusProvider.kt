package net.ryuya_dev.ctslivetranslate.guard

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig

/** 呼び出し元を UID で検証し、状態報告だけを受け付ける。 */
class GuardStatusProvider : ContentProvider() {
    override fun onCreate() = true

    private fun authorizedContext(): Context {
        val uid = Binder.getCallingUid()
        val ctx = context ?: throw SecurityException("プロバイダを初期化できません")
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID) return ctx
        val targetUid = runCatching {
            ctx.packageManager.getPackageUid(TweaksConfig.TARGET_PACKAGE, 0)
        }.getOrNull()
        if (uid != targetUid) throw SecurityException("許可されていない UID: $uid")
        return ctx
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = authorizedContext()
        require(method == REPORT && extras != null)
        val processName = requireNotNull(arg)
        require(TweaksConfig.isSupportedReportProcess(processName) && processName.length <= 256)
        val uid = Binder.getCallingUid()
        val system = TweaksConfig.isSystemServerProcess(processName)
        require(uid == Process.myUid() || system == (uid == Process.SYSTEM_UID))
        val strikes = extras.getInt("strikes", -1)
        require(strikes in 0..CrashGuard.MAX_STRIKES)
        GuardStatusStore.saveReport(
            ctx,
            GuardStatusStore.Report(
                processName = if (system) TweaksConfig.SYSTEM_SERVER_PACKAGE else processName,
                blocked = extras.getBoolean("blocked"),
                strikes = strikes,
                moduleVersion = extras.getInt("moduleVersion"),
                resetEpoch = extras.getLong("resetEpoch"),
                updatedAt = System.currentTimeMillis(),
                pid = Binder.getCallingPid(),
                hooksActive = extras.getBoolean("hooksActive"),
                bootCount = GuardStatusStore.bootCount(ctx),
            ),
        )
        return Bundle.EMPTY
    }

    private fun unsupported(): Nothing {
        authorizedContext()
        throw UnsupportedOperationException("状態報告のみ受け付けます")
    }

    override fun getType(uri: Uri): String? = unsupported()
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = unsupported()
    override fun insert(uri: Uri, values: ContentValues?): Uri? = unsupported()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?): Int = unsupported()

    companion object {
        private const val REPORT = "report_guard"

        fun report(context: Context, processName: String, blocked: Boolean, strikes: Int,
            resetEpoch: Long, hooksActive: Boolean) {
            val data = Bundle().apply {
                putBoolean("blocked", blocked)
                putInt("strikes", strikes)
                putLong("resetEpoch", resetEpoch)
                putInt("moduleVersion", BuildConfig.VERSION_CODE)
                putBoolean("hooksActive", hooksActive)
            }
            val uri = Uri.parse("content://${BuildConfig.APPLICATION_ID}.guard")
            checkNotNull(context.contentResolver.call(uri, REPORT, processName, data))
        }
    }
}
