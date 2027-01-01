plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ═══════════════════════════════════════════════════════════════════════
//  Ribbon 网关 —— 只走云端构建
// ═══════════════════════════════════════════════════════════════════════
//  本机没有 Android SDK，构建一律在 GitHub Actions 上跑。
//  签名材料由 workflow 通过环境变量注入：
//    RIBBON_STORE_FILE / RIBBON_STORE_PASSWORD / RIBBON_KEY_ALIAS / RIBBON_KEY_PASSWORD
// ═══════════════════════════════════════════════════════════════════════

// 只有真正产出 release 包的任务才要求 keystore；lintRelease / testReleaseUnitTest 等
// 只检查不签名，不能被「名字含 release」误伤成强制 keystore。
val releaseSigningRequired = gradle.startParameter.taskNames
    .map { it.substringAfterLast(':').lowercase() }
    .any { it in setOf("assemblerelease", "bundlerelease", "packagerelease") }

fun signingValue(key: String): String =
    System.getenv(key)?.takeIf { it.isNotBlank() }
        ?: (project.findProperty(key) as String?)?.takeIf { it.isNotBlank() }
        ?: ""

android {
    namespace = "com.ribbon.app"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.ribbon.app"
        minSdk = 26
        targetSdk = 37

        // versionCode 由 CI 从 gh-pages 的 latest.json 读已发布值再 +1 注入。
        // 不注入时用这个基线，仅作本地占位 —— 本机不出包。
        val vc = (findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = vc
        versionName = (findProperty("versionName") as String?)?.takeIf { it.isNotBlank() }
            ?: "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // 固定 debug 签名：CI 每次构建用同一把钥匙，覆盖安装不用卸载
        create("fixedDebug") {
            storeFile = file("debug.keystore")
            storePassword = "ribbon-debug"
            keyAlias = "ribbon"
            keyPassword = "ribbon-debug"
            storeType = "PKCS12"
        }
        create("release") {
            if (releaseSigningRequired) {
                val ksPath = signingValue("RIBBON_STORE_FILE")
                val storePw = signingValue("RIBBON_STORE_PASSWORD")
                // 不允许弱口令回退：拿不到正式口令就中断构建。
                // 静默用弱口令签出包发出去，事后极难发现（签名指纹变了，用户装不上更新）。
                if (ksPath.isEmpty() || !file(ksPath).exists()) {
                    error("缺少 release keystore：请设置 RIBBON_STORE_FILE")
                }
                if (storePw.isEmpty()) {
                    error("缺少签名口令：请设置 RIBBON_STORE_PASSWORD")
                }
                storeFile = file(ksPath)
                storePassword = storePw
                keyAlias = signingValue("RIBBON_KEY_ALIAS").ifEmpty { "ribbon" }
                keyPassword = signingValue("RIBBON_KEY_PASSWORD").ifEmpty { storePw }
            }
        }
    }

    buildTypes {
        debug {
            // R8 全开：与 release 同一套规则，包更小、启动更快；崩溃堆栈按 mapping 反查。
            // debuggable 构建会被 AGP 强制关闭优化和混淆，所以这里关掉 debuggable（仍用 debug 签名）。
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("fixedDebug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            // Gradle 9 的 Property.assign 只收 JvmTarget，不收字符串
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/**",
            "kotlin/**",
            "DebugProbesKt.bin",
            "kotlin-tooling-metadata.json",
            "kotlin-project-structure-metadata.json",
        )
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

dependencies {
    // ── Compose ──────────────────────────────────────────────────────
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // ── AndroidX 基础 ────────────────────────────────────────────────
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.12.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")

    // ── 协程 ─────────────────────────────────────────────────────────
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // ── 液态玻璃（com.kyant 的 Compose 库，jar 形式，不在 Maven）─────
    // backdrop：毛玻璃背景；shapes：continuous 曲率圆角。
    // 本地 jar 直接引用，没有 Maven 坐标。
    implementation(
        files(
            "libs/backdrop-2.0.1.jar",
            "libs/shapes-1.2.1.jar",
        )
    )

    // ── 网络 / JSON ──────────────────────────────────────────────────
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // org.json 运行时用 android.jar 内置类，不进主依赖（避免重复类）。

    // ── 测试 ─────────────────────────────────────────────────────────
    testImplementation("junit:junit:4.13.2")
    // 单元测试要用真的 org.json：android.jar 里那份是空壳
    testImplementation("org.json:json:20260814")
}
