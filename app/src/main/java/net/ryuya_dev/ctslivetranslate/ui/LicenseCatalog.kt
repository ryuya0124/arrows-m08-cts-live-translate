package net.ryuya_dev.ctslivetranslate.ui

import androidx.annotation.StringRes
import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.R

internal enum class LicenseText(@param:StringRes val label: Int, val assetPath: String) {
    APACHE(R.string.license_apache, "legal/APACHE-2.0.txt"),
    KOTLIN(R.string.license_kotlin, "legal/KOTLIN-2.5.0.txt"),
    // MIT の著作権表記は本アプリと xposed-runtime-kit で異なる。
    PROJECT(R.string.license_mit, "legal/PROJECT-MIT.txt"),
    RUNTIME_KIT(R.string.license_mit, "legal/XPOSED-RUNTIME-KIT-MIT.txt"),
}

/** リリースの実行時依存をライブラリごとにまとめ、同じ本文を共有する。 */
internal enum class LicenseEntry(
    @param:StringRes val title: Int,
    val license: LicenseText,
    vararg val modules: String,
) {
    PROJECT(R.string.app_name, LicenseText.PROJECT),
    LIBXPOSED(
        R.string.component_libxposed, LicenseText.APACHE,
        "io.github.libxposed:service:102.0.0",
        "io.github.libxposed:interface:102.0.0",
    ),
    RUNTIME_KIT(
        R.string.component_runtime_kit, LicenseText.RUNTIME_KIT,
        "dev.ryuya.xposedkit:xposed-runtime-kit:0.2.2",
    ),
    MATERIAL(
        R.string.component_material, LicenseText.APACHE,
        "com.google.android.material:material:1.14.0",
    ),
    ANDROIDX(R.string.component_androidx, LicenseText.APACHE),
    KOTLIN(
        R.string.component_kotlin, LicenseText.KOTLIN,
        "org.jetbrains.kotlin:kotlin-stdlib:2.5.0",
    ),
    KOTLIN_JDK(
        R.string.component_kotlin_jdk, LicenseText.APACHE,
        "org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22",
    ),
    COROUTINES(
        R.string.component_coroutines, LicenseText.APACHE,
        "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.6.4",
    ),
    ANNOTATIONS(
        R.string.component_annotations, LicenseText.APACHE,
        "org.jetbrains:annotations:13.0",
    ),
    ERROR_PRONE(
        R.string.component_error_prone, LicenseText.APACHE,
        "com.google.errorprone:error_prone_annotations:2.15.0",
    ),
    LISTENABLE_FUTURE(
        R.string.component_listenable_future, LicenseText.APACHE,
        "com.google.guava:listenablefuture:1.0",
    ),
    JSPECIFY(R.string.component_jspecify, LicenseText.APACHE, "org.jspecify:jspecify:1.0.0");

    val version: String?
        get() = if (this == PROJECT) BuildConfig.VERSION_NAME else modules.firstOrNull()?.substringAfterLast(':')
}
