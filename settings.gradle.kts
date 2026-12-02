pluginManagement {
    // 阿里云镜像在前、官方源在后:国内网络下可直连,其它环境也照常可用
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        google()
        mavenCentral()
    }
}

rootProject.name = "location"
include(":app")
// 宿主与插件共同依赖的契约(接口定义)
include(":contract")
// 采集插件:各自编译成独立 DEX 包,内置在宿主里,也可由服务器下发更新
include(":plugin-location")
include(":plugin-device")
include(":plugin-cellwifi")
include(":plugin-sensor")
include(":plugin-apps")
