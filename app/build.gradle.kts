import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kaicreator.location"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.kaicreator.location"
        minSdk = 26
        targetSdk = 34
        versionCode = 6
        versionName = "0.3.1"

        // 上报地址与接入令牌的出厂默认值;可在 App 设置页覆盖。都只从 gradle 属性读,不进仓库:
        //   -PLOCATION_DEFAULT_SERVER_URL=https://.../location/v1/report
        //   -PLOCATION_INGEST_TOKEN=...        (也可写在 ~/.gradle/gradle.properties)
        fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val serverUrl = (project.findProperty("LOCATION_DEFAULT_SERVER_URL") as String?)
            ?: "https://ci.kaicreator.com/location/v1/report"
        val token = (project.findProperty("LOCATION_INGEST_TOKEN") as String?) ?: ""
        buildConfigField("String", "DEFAULT_SERVER_URL", quoted(serverUrl))
        buildConfigField("String", "DEFAULT_INGEST_TOKEN", quoted(token))
        // v2:legacyDeviceIds 归并、logs 增量上报、logLevel 配置;服务器对 v1 保持 0.2.0 老形态
        buildConfigField("int", "PROTOCOL_VERSION", "2")

        // 插件验签公钥:与 signing/plugin-signing.key 配对,由 tools/PluginTool.java keygen 生成
        val pluginPublicKey: String = File(rootDir, "signing/plugin-signing.pub.hex").readText().trim()
        require(pluginPublicKey.matches(Regex("[0-9a-f]{40,400}"))) { "signing/plugin-signing.pub.hex 不是合法的十六进制公钥" }
        buildConfigField("String", "PLUGIN_PUBLIC_KEY", quoted(pluginPublicKey))
    }

    // 0.3.0 起签名密钥是**协议的一部分**:设备 ID 由 ANDROID_ID 派生,而 ANDROID_ID 按
    // 签名密钥×用户×设备计算——换 key = 全部设备 ID 变化 + 已装设备无法覆盖升级。
    // 已装机群(0.2.0)用的是构建机 ~/.android/debug.keystore,0.3.0 必须沿用同一把:
    //   固化副本放仓库外(如 C:/Dev/keys/xcare-debug.jks),构建机通过 gradle 属性指向它;
    //   -PXCARE_KEYSTORE=<path> -PXCARE_KEYSTORE_PASSWORD=<pwd> [-PXCARE_KEY_ALIAS=<alias>]
    // 未配置时回落 AGP 默认 debug key(仅限构建机本人使用,CI 必须配置)。
    signingConfigs {
        val ksPath = project.findProperty("XCARE_KEYSTORE") as String?
        if (ksPath != null) {
            create("xcare") {
                storeFile = File(ksPath)
                storePassword = (project.findProperty("XCARE_KEYSTORE_PASSWORD") as String?) ?: "android"
                keyAlias = (project.findProperty("XCARE_KEY_ALIAS") as String?) ?: "androiddebugkey"
                keyPassword = (project.findProperty("XCARE_KEYSTORE_PASSWORD") as String?) ?: "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("xcare") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // 0.3.0 起宿主允许 AndroidX(0.2.0 兼容线仍留在旧 APK,不受影响);
    // 定位 / 存储 / 网络仍全用系统框架 API,唯一的第三方依赖是 WorkManager 调度地板
    implementation(project(":contract"))
    implementation("androidx.work:work-runtime:2.9.1")
    // 全局关掉了 Kotlin 默认标准库依赖(插件包不带它),宿主显式声明:插件运行时就用宿主这一份
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
    testImplementation("junit:junit:4.13.2")
    // JVM 单测里的 android.jar 是 mockable 桩,org.json 方法全部抛"not mocked";引入真实现覆盖
    testImplementation("org.json:json:20240303")
}
