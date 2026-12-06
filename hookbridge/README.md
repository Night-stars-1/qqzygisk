# hookbridge

同一份 Hook 代码同时运行在 Zygisk（ZygoteLoader + AndroidVMTools）与 LSPosed（libxposed API 101/102）下。

## 依赖

```kotlin
// settings.gradle.kts：本仓库内直接 include(":hookbridge")；其他项目可 ./gradlew :hookbridge:publishToMavenLocal 后使用 mavenLocal()
dependencies {
    implementation("io.github.nightstars1:hookbridge:1.0.0")
    compileOnly("io.github.libxposed:api:102.0.0") // 使用 LSPosed 入口时需要
}
```

AndroidVMTools 作为传递依赖引入；libxposed API 由 LSPosed 在运行时提供，不打进 APK。混淆规则随库的 `consumer-rules.pro` 自动生效。

## 入口

Zygisk（ZygoteLoader 的 `main()`）：

```kotlin
HookBridge.installZygisk { packageName, classLoader -> MyHooks.init(packageName, classLoader) }
```

LSPosed：入口类写入 `src/main/resources/META-INF/xposed/java_init.list`，并提供同目录下的 `module.prop`（`minApiVersion=101`、`targetApiVersion=102`）与 `scope.list`。

```kotlin
class XposedEntry : HookBridgeXposedModule() {
    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        MyHooks.init(param.packageName, param.classLoader)
    }
}
```

已有自己的 `XposedModule` 子类时，在 `onModuleLoaded` 里调用 `XposedHookBridge.attach(this)`。

## Hook

拦截链（对齐 libxposed `Chain`，参数下标不含 `this`）：

```kotlin
method.intercept { chain ->
    if (chain.arg(0) == null) return@intercept null // 跳过原方法
    chain.proceed()
}
```

before/after：

```kotlin
method.hook {
    before { args[0] = "x" }          // 改参数；给 result 赋值则跳过原方法和 after
    after { result = result ?: "y" }  // 原方法抛异常时不调用 after
}
```

`MemberResolver.hook` / `hookAll` 是 KavaRef 便捷扩展，需自行依赖 `kavaref-core`。

## 行为约定

- 拦截器抛出的异常按 libxposed `PROTECTIVE` 处理：proceed 前抛出则记录日志并执行原方法；proceed 后抛出则返回原方法结果或重新抛出原方法异常。
- `HookBridge.hook` 成功后自动登记到 `HookDeoptimizer`；`HookDeoptimizer.deoptimize` 用于让内联了目标方法的调用方回到解释执行，已 Hook 的目标不会被去优化。
- Zygisk 后端 `proceed(args)` 会校验引用参数类型后写回调用帧。
