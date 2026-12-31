import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

// 打包用的 Python 解释器：优先 -Pjmcomic.buildPython=... 或环境变量 JMCOMIC_BUILD_PYTHON，
// 都没有时才使用本机默认的 Anaconda 路径（需要 Python 3.13，且已安装下面 pip 清单中的包）。
val jmBuildPython = providers.gradleProperty("jmcomic.buildPython")
    .orElse(providers.environmentVariable("JMCOMIC_BUILD_PYTHON"))
    .orElse("F:/Anaconda3/python.exe")

// release 签名配置从项目根目录的 keystore.properties 读取；文件不存在时退回未签名构建。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.jmcomic.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jmcomic.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 441
        versionName = "4.4.1"

        // Chaquopy 需要指定 ABI
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (keystorePropsFile.exists()) signingConfigs.getByName("release") else null
        }
        debug {
            // 调试包同样带上别名，便于与 release 共存排查
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
    }
}

// Chaquopy：内嵌 Python 运行 jmcomic
chaquopy {
    defaultConfig {
        version = "3.13"
        buildPython(jmBuildPython.get())
        pip {
            // jmcomic 依赖 curl_cffi（安卓不可用），用 requests 替代，故 --no-deps 手动补齐全部依赖
            options("--no-deps")
            // 构建机访问 chaquo.com / pythonhosted 很慢，放宽单次读取超时并增加重试
            options("--timeout", "120", "--retries", "8")
            // jmcomic 本体：固定为已核对过 jm_toolkit/jm_plugin API 的 2.7.0
            install("jmcomic==2.7.0")
            install("commonx")
            // requests 及其依赖
            install("requests")
            install("urllib3")
            install("certifi")
            install("charset-normalizer")
            install("idna")
            // 图片处理 / 加密（pillow 的 Android 版依赖 chaquopy-libjpeg）
            install("pillow")
            install("chaquopy-libjpeg")
            install("pycryptodome")
            // pyzipper 的 AES 后端实际导入的是 Cryptodome（pycryptodomex），两者都需要
            install("pycryptodomex")
            install("PyYAML")
            // flask 及其依赖
            install("flask")
            install("werkzeug")
            install("jinja2")
            install("click")
            install("itsdangerous")
            install("blinker")
            install("markupsafe")
            // PDF 由内置流式写入器生成，密码功能通过 pikepdf.py 调用 pypdf。
            install("pypdf")
            // 加密 ZIP(AES)：pyzipper（pycryptodomex 已在上方安装）
            install("pyzipper")
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
}
