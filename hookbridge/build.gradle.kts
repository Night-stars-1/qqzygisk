plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

android {
    namespace = "io.github.nightstars1.hookbridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.androidvmtools)
    // 由 LSPosed 在运行时提供；Zygisk 路径从不加载这些类。
    compileOnly(libs.libxposed.api)
    // 仅 KavaRefHooks.kt 的便捷扩展使用；不用 KavaRef 的项目不受影响。
    compileOnly(libs.kavaref.core)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "io.github.nightstars1"
            artifactId = "hookbridge"
            version = "1.0.0"
            afterEvaluate {
                from(components["release"])
            }
        }
    }
}
