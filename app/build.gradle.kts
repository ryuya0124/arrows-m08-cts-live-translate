import java.util.Properties

plugins {
    id("com.android.application")
}

// 署名設定ファイルの読み込み（環境変数またはユーザーホーム配下から取得）
val signingPropsPath =
    System.getenv("CTS_LIVE_TRANSLATE_SIGNING_PROPS")
        ?: "${System.getProperty("user.home")}/.android/keystores/arrows-m08-cts-live-translate-signing.properties"
val signingPropsFile = rootProject.file(signingPropsPath)
val releaseSigningProps =
    Properties().apply {
        if (signingPropsFile.isFile) {
            signingPropsFile.inputStream().use { load(it) }
        }
    }

android {
    namespace = "net.ryuya_dev.ctslivetranslate"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "net.ryuya_dev.ctslivetranslate"
        minSdk = 35
        targetSdk = 36
        versionCode = 117
        versionName = "1.1.7"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("ja", "en")
    }

    signingConfigs {
        if (signingPropsFile.isFile) {
            create("release") {
                storeFile = signingPropsFile.parentFile.resolve(releaseSigningProps.getProperty("storeFile"))
                storePassword = releaseSigningProps.getProperty("storePassword")
                keyAlias = releaseSigningProps.getProperty("keyAlias")
                keyPassword = releaseSigningProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            vcsInfo { include = false }
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (signingPropsFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            // libxposed メタデータ (META-INF/xposed/**) 以外の不要なリソース・メタファイルを徹底除外
            excludes +=
                listOf(
                    "DebugProbesKt.bin",
                    "kotlin/**",
                    "META-INF/*.version",
                    "META-INF/androidx/**",
                    "META-INF/services/kotlinx.*",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/*.kotlin_module",
                )
        }
    }
}

tasks.withType<Test>().configureEach {
    // ライセンス本文だけを変更した場合も検証をやり直す。
    inputs.dir("src/main/assets/legal")
    inputs.file(rootProject.file("LICENSE"))
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("dev.ryuya.xposedkit:xposed-runtime-kit:0.2.2")
    implementation("com.google.android.material:material:1.14.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("io.github.libxposed:api:102.0.0")
}
