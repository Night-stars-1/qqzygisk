plugins {
    alias(libs.plugins.android.application)
//    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.java.zygisk)
    alias(libs.plugins.lsparanoid)
    alias(libs.plugins.compose.compiler)
}

zygisk {
    packages("com.tencent.mobileqq", "com.tencent.mm", "com.ss.android.ugc.aweme")

    id = "com_qm.qqzygisk"
    name = "qqhook"
    author = "night_star"
    description = "QQ、微信与抖音本地表情面板"
    entrypoint = "com.qm.qqzygisk.Main"
    archiveName = "qqhook"
    dir = "adb/qqzygisk"
    updateJson = "https://raw.githubusercontent.com/Night-stars-1/qqzygisk/master/update.json"
    // 安装脚本把 APK 复制到各宿主私有目录，供 Zygisk 模式注入模块资源
    includeModuleApk = true
    // KernelSU v3.3.2+：Zygisk 库未变时免重启替换模块目录（WebUI 立即更新），否则照常重启后生效
    hotInstall = true
    moduleFiles("customize.d", "src/magisk/customize.d")
    moduleFiles("", "src/magisk/uninstall.sh")
}

android {
    namespace = "com.qm.qqzygisk"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.qm.qqzygisk"
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 48
        versionName = "1.44-rc.2"
        ndk.abiFilters.addAll(arrayOf("armeabi-v7a", "arm64-v8a"))
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
//    kotlinOptions {
//        jvmTarget = JavaVersion.VERSION_17.toString()
//    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    packaging {
        resources.excludes.addAll(
            arrayOf(
                "kotlin/**",
                "kotlin-tooling-metadata.json",
                "**.bin"
            )
        )
    }
//    applicationVariants.all {
//        val variant = name.capitalizeUS()
//        val copyMagiskProperties = tasks.register("copyMagiskProperties$variant", Copy::class) {
//                val outPath = layout.buildDirectory.dir("intermediates/java_res/${variant.lowercase()}/process${variant}JavaRes/out")
//
//                from(layout.buildDirectory.dir("generated/properties/${variant.lowercase()}"))
//                into(outPath)
//        }
//        val copyMagiskPackages = tasks.register("copyMagiskPackages$variant", Copy::class) {
//            val outPath = layout.buildDirectory.dir("intermediates/java_res/${variant.lowercase()}/process${variant}JavaRes/out/packages")
//
//            from(layout.buildDirectory.dir("generated/packages/${variant.lowercase()}"))
//            into(outPath)
//        }
//        afterEvaluate {
//            copyMagiskProperties.configure {
//                dependsOn(
//                    tasks.named("generateInitialPackages${variant}"),
//                    tasks.named("generateModuleProp${variant}"),
//                    tasks.named("merge${variant}JavaResource")
//                )
//            }
//            copyMagiskPackages.configure {
//                dependsOn(copyMagiskProperties)
//            }
//            tasks.named("package${variant}") {
//                dependsOn(copyMagiskProperties, copyMagiskPackages)
//            }
////            tasks.named("mergeMagisk${variant}") {
////                enabled = false
////            }
//        }
//    }

    androidResources.additionalParameters += listOf("--allow-reserved-package-id", "--package-id", "0x15")
    testOptions.unitTests.all {
        it.maxHeapSize = "2048m"
    }
}

val webRootDir = rootProject.layout.projectDirectory.dir("webroot")
val isWindows = System.getProperty("os.name").lowercase().contains("windows")

/**
 * 在 webroot 目录下执行 pnpm。Windows 上 pnpm 是 .cmd 脚本，必须经由 cmd /d /c 调用。
 */
fun Exec.runPnpm(vararg args: String) {
    workingDir = webRootDir.asFile
    if (isWindows) {
        commandLine("cmd", "/d", "/c", (listOf("pnpm") + args).joinToString(" "))
    } else {
        commandLine(*(listOf("pnpm") + args).toTypedArray())
    }
}

/**
 * 校验前端构建产物确实存在且 index.html 引用的本地 JS/CSS 均非空，缺失时直接失败而不是打包空 Web。
 */
fun validateWebDist(distDir: File) {
    val indexHtml = File(distDir, "index.html")
    check(indexHtml.isFile) {
        "Web UI 未构建：缺少 ${indexHtml.absolutePath}，请确认 webroot 前端构建成功"
    }
    val html = indexHtml.readText(Charsets.UTF_8)
    val assets = Regex("""(?:src|href)\s*=\s*["']([^"']+)["']""")
        .findAll(html)
        .map { it.groupValues[1] }
        .filter { ref ->
            !ref.startsWith("http://") && !ref.startsWith("https://") &&
                !ref.startsWith("//") && !ref.startsWith("data:") && !ref.startsWith("#")
        }
        .map { it.substringBefore('?').substringBefore('#').removePrefix("/").removePrefix("./") }
        .filter { it.endsWith(".js") || it.endsWith(".css") }
        .toList()
    check(assets.isNotEmpty()) {
        "Web UI 产物异常：${indexHtml.absolutePath} 未引用任何本地 JS/CSS"
    }
    assets.forEach { relativePath ->
        val asset = File(distDir, relativePath)
        check(asset.isFile && asset.length() > 0L) {
            "Web UI 产物缺失或为空：${asset.absolutePath}"
        }
    }
}

val installWebDependencies = tasks.register<Exec>("installWebDependencies") {
    group = "web"
    description = "安装 webroot 前端依赖"
    runPnpm("install", "--frozen-lockfile")
}

val buildWebUi = tasks.register<Exec>("buildWebUi") {
    group = "web"
    description = "构建 webroot 前端产物"
    dependsOn(installWebDependencies)
    runPnpm("run", "build")
    doLast {
        validateWebDist(webRootDir.dir("dist").asFile)
    }
}

zygisk {
    moduleFiles("webroot", files(webRootDir.dir("dist")).builtBy(buildWebUi))
}

dependencies {
    implementation(libs.androidx.exifinterface)
    implementation(libs.r8.annotations)
    implementation(project(":hookbridge"))
    implementation(project(":hookbridge:activity"))
    implementation(libs.androidvmtools)
    implementation(libs.zygote.runtime)
    implementation(libs.kavaref.core)
    implementation(libs.kavaref.extension)
    implementation(libs.browser)
    implementation(libs.material.components)
    implementation(libs.appcompat)
    implementation(libs.dexkit)

    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.material3)
    implementation(libs.markwon.core)
    implementation(libs.markwon.tables)
    implementation(libs.okhttp)
    implementation(libs.jsoup)
    implementation(libs.androidx.compose.ui.tooling.preview)

    compileOnly(libs.libxposed.api)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")

//    implementation(files("libs/runtime-release.aar"))
}
