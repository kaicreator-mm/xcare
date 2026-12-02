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
        versionCode = 2
        versionName = "0.2.0"

        // 上报地址与接入令牌的出厂默认值;可在 App 设置页覆盖。都只从 gradle 属性读,不进仓库:
        //   -PLOCATION_DEFAULT_SERVER_URL=https://.../location/v1/report
        //   -PLOCATION_INGEST_TOKEN=...        (也可写在 ~/.gradle/gradle.properties)
        fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val serverUrl = (project.findProperty("LOCATION_DEFAULT_SERVER_URL") as String?)
            ?: "https://ci.kaicreator.com/location/v1/report"
        val token = (project.findProperty("LOCATION_INGEST_TOKEN") as String?) ?: ""
        buildConfigField("String", "DEFAULT_SERVER_URL", quoted(serverUrl))
        buildConfigField("String", "DEFAULT_INGEST_TOKEN", quoted(token))
        buildConfigField("int", "PROTOCOL_VERSION", "1")

        // 插件验签公钥:与 signing/plugin-signing.key 配对,由 tools/PluginTool.java keygen 生成
        val pluginPublicKey: String = File(rootDir, "signing/plugin-signing.pub.hex").readText().trim()
        require(pluginPublicKey.matches(Regex("[0-9a-f]{40,400}"))) { "signing/plugin-signing.pub.hex 不是合法的十六进制公钥" }
        buildConfigField("String", "PLUGIN_PUBLIC_KEY", quoted(pluginPublicKey))
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 未配置正式签名时沿用 debug key,保证 assembleRelease 的产物可直接安装
            signingConfig = signingConfigs.getByName("debug")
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
    // 运行时不依赖任何第三方库;定位 / 存储 / 网络 / 调度 / 安装全部用系统框架 API
    implementation(project(":contract"))
    // 全局关掉了 Kotlin 默认标准库依赖(插件包不带它),宿主显式声明:插件运行时就用宿主这一份
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
    testImplementation("junit:junit:4.13.2")
}
