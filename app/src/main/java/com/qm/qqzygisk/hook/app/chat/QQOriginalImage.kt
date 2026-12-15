package com.qm.qqzygisk.hook.app.chat

import android.os.Handler
import android.os.Looper
import com.qm.qqzygisk.hook.utils.Log
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 和 QQ 的查看原图共用下载器。只为用户正在保存的消息请求原图，由 QQ 处理下载授权。 */
internal object QQOriginalImage {
    private const val DOWNLOADER = "com.tencent.mobileqq.aio.msglist.holder.base.AIOPicDownloader"
    private const val ORIGINAL = 1
    private val main = Handler(Looper.getMainLooper())

    /** 只从预览工作线程调用。宿主回调可能在主线程执行，不能在主线程等待。 */
    fun download(message: Any, element: Any): String? {
        check(Looper.myLooper() !== Looper.getMainLooper())
        val path = CompletableFuture<String?>()
        val start = Runnable {
            if (path.isDone) return@Runnable
            runCatching { request(message, element, path) }.onFailure {
                Log.debug("QQ 原图接口不可用 (${it.javaClass.simpleName})")
                path.complete(null)
            }
        }
        if (!main.post(start)) return null
        return try {
            path.get(8, TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            Log.debug("等待 QQ 原图回调超时")
            null
        } finally {
            main.removeCallbacks(start)
            path.cancel(false)
        }
    }

    private fun request(message: Any, element: Any, path: CompletableFuture<String?>) {
        val type = NtMsgAccess.loadClass(DOWNLOADER) ?: error("未找到原图下载器")
        val instance = type.fields.single { it.type == type && Modifier.isStatic(it.modifiers) }.get(null)
        // QQ 混淆了下载方法和消息适配器的名称，按参数类型匹配，不依赖方法短名。
        val download = type.declaredMethods.single { method ->
            val p = method.parameterTypes
            p.size == 6 && p[0].isInstance(element) && p[1].isEnum && p[2].isInterface &&
                p[3] == Integer.TYPE && p[4] == Integer.TYPE && p[5].name == "kotlin.jvm.functions.Function1"
        }
        val params = download.parameterTypes
        val original = params[1].enumConstants!!.single { (it as Enum<*>).name == "PIC_DOWNLOAD_ORI" }
        val adapter = type.declaredClasses.single { params[2].isAssignableFrom(it) && !it.isInterface }
        val constructor = adapter.constructors.single {
            val p = it.parameterTypes
            p.size == 4 && p[0].isInstance(message) && p[1] == Integer.TYPE && p[2] == Integer.TYPE &&
                p[3].name == "kotlin.jvm.internal.DefaultConstructorMarker"
        }
        // Kotlin 默认参数掩码 2，沿用 QQ 的第二个构造参数默认值。
        val source = constructor.newInstance(message, 0, 2, null)
        val callbackType = params[5]
        val loader = checkNotNull(callbackType.classLoader)
        val unit = loader.loadClass("kotlin.Unit").getField("INSTANCE").get(null)
        val messageId = NtMsgAccess.invokeNoArg(message, "getMsgId") ?: error("缺少消息编号")
        val elementId = NtMsgAccess.invokeNoArg(element, "getElementId") ?: error("缺少图片编号")
        val callback = Proxy.newProxyInstance(loader, arrayOf(callbackType)) { proxy, method, args ->
            when (method.name) {
                "invoke" -> {
                    val info = args?.firstOrNull()
                    // 同一次原图请求也会收到缩略图通知。不能用先到的文件路径或缩略图错误结束请求。
                    if (info == null) {
                        path.complete(null)
                    } else if (!path.isDone && NtMsgAccess.invokeNoArg(info, "getFileDownType") == ORIGINAL &&
                        NtMsgAccess.invokeNoArg(info, "getMsgId") == messageId &&
                        NtMsgAccess.invokeNoArg(info, "getMsgElementId") == elementId
                    ) {
                        val success = NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(info, "getFileErrCode")) == 0L &&
                            NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(info, "getFileSrvErrCode")) == 0L
                        path.complete(if (success) NtMsgAccess.invokeNoArg(info, "getFilePath") as? String else null)
                    }
                    unit
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "QQOriginalImageCallback"
                else -> null
            }
        }
        download.invoke(instance, element, original, source, 0, 0, callback)
    }
}
