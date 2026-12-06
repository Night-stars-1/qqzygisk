# Zygisk：LoadedApk.createOrUpdateClassLoaderLocked 与该方法互换入口，按名称反射查找且自调用即调用原方法。
-keep class io.github.nightstars1.hookbridge.ZygiskBootstrap {
    private static void createOrUpdateClassLoaderLocked(java.lang.Object, java.lang.Object);
}

# LSPosed（libxposed API 101+）：入口类由 META-INF/xposed/java_init.list 指定，混淆后同步改写该文件。
-dontwarn io.github.libxposed.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# 可选的 KavaRef 扩展；未依赖 KavaRef 的项目不会调用它。
-dontwarn com.highcapable.kavaref.**
