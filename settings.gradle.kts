pluginManagement {
    repositories {
        // 官方仓库优先，第三方镜像只作兜底（镜像优先有供应链投毒面）。
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // terminal-emulator / terminal-view 是本地模块；JitPack 只为
        // libadb-android（无线调试自连）一个依赖，官方仓库没有该坐标。
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
    }
}
rootProject.name = "app"

include(":app")
include(":terminal-emulator")
include(":terminal-view")

