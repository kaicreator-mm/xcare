plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// 宿主与采集插件共同依赖的契约:只放接口和共享的数据类型,不带任何实现。
android {
    namespace = "com.kaicreator.location.contract"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // 标准库只在编译期可见,不打进包:运行时由宿主的类加载器提供
    compileOnly("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
}
