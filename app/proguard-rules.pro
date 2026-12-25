# ==============================================================================
# CTS Live Translate R8 Full Mode 最適化ルール
# ==============================================================================

# 積極的なインライン化・アクセス最適化・内部パッケージ集約を有効化
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'o'

# デバッグ・詳細ログのみリリースから除去（診断用の i / w / e は保持）
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Vector (libxposed API 102) のエントリーポイントとライフサイクルメソッドのみ保持
-keep class net.ryuya_dev.ctslivetranslate.hook.CtsLiveTranslateModule {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onSystemServerStarting(io.github.libxposed.api.XposedModuleInterface$SystemServerStartingParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
    public boolean onHotReloading(io.github.libxposed.api.XposedModuleInterface$HotReloadingParam);
    public void onHotReloaded(io.github.libxposed.api.XposedModuleInterface$HotReloadedParam);
}

# Android Manifest 登録コンポーネント
-keep class net.ryuya_dev.ctslivetranslate.guard.GuardStatusProvider { *; }
-keep class io.github.libxposed.service.XposedProvider { *; }

# libxposed service の Binder / AIDL / Parcelable 境界のみ保持
-keep class io.github.libxposed.service.XposedServiceHelper {
    static void onBinderReceived(android.os.IBinder);
}
-keep interface io.github.libxposed.service.I* { *; }
-keep class io.github.libxposed.service.I*$Stub { *; }
-keep class io.github.libxposed.service.I*$Stub$Proxy { *; }
-keep class io.github.libxposed.service.* implements android.os.Parcelable {
    public static final ** CREATOR;
}

# 実行時に Vector が提供する API の参照を許可する
-dontwarn io.github.libxposed.api.**
-dontwarn io.github.libxposed.annotation.**

# xposed-runtime-kit の任意機能である第 2 層の DexKit スキャナーは使用しないため、R8 のクラス欠落警告を抑制する。
-dontwarn org.luckypray.dexkit.**
