pluginManagement {
    repositories {
        // 只用官方仓库。第三方镜像（腾讯等）无 verification metadata 时
        // 能对官方缺失/被劫持的坐标投毒，故不再默认启用；国内本地构建
        // 需要镜像时用 ~/.gradle/init.gradle.kts 自行添加并自担风险。
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // terminal-emulator / terminal-view 是本地模块；JitPack 只为
        // libadb-android（无线调试自连）一个依赖，官方仓库没有该坐标。
        // content 过滤把 JitPack 限定到该 group，其余坐标绝不从
        // JitPack 解析，缩小无 verification metadata 的投毒面。
        google()
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
            content {
                includeGroup("com.github.MuntashirAkon")
                includeGroup("com.github.MuntashirAkon.spake2-java")
            }
        }
    }
}
rootProject.name = "app"
include(":app")
include(":terminal-emulator")
include(":terminal-view")
