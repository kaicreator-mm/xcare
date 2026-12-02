plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 采集插件:编译成一个只含自身类与契约类的 DEX 包(不安装,由宿主加载)。
android {
    namespace = "com.kaicreator.location.plugin.location"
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
    implementation(project(":contract"))
    // 仅单元测试运行期需要标准库(不影响打进 .spk 的产物)
    testImplementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
    testImplementation("junit:junit:4.13.2")
}
