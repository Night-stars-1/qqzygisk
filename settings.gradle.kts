pluginManagement {
    includeBuild("ZygoteLoader")
    repositories {
        mavenLocal()
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
        maven("https://central.sonatype.com/repository/maven-snapshots")
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenLocal()
        google()
        mavenCentral()
        maven("https://central.sonatype.com/repository/maven-snapshots")
    }
}

rootProject.name = "qqzygisk"
include(":app")
include(":hookbridge")
include(":hookbridge:activity")
// AndroidVMTools / ZygoteLoader 已发布到 Maven Central；这里改用子模块源码，未发布的改动也能立即生效。
includeBuild("AndroidVMTools") {
    dependencySubstitution {
        substitute(module("io.github.night-stars-1:androidvmtools")).using(project(":"))
    }
}
// pluginManagement 中的 includeBuild 只提供插件；这里再次引入，使插件添加的 runtime 依赖替换为本地源码。
includeBuild("ZygoteLoader") {
    dependencySubstitution {
        substitute(module("io.github.night-stars-1:zygoteloader-runtime")).using(project(":zygoteloader-runtime"))
    }
}
