package com.qm.qqzygisk.hook.app.hooker

import com.qm.qqzygisk.hook.app.QQMethodCode
import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.data.HostData.appClassLoader
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.HostClassScanner
import com.qm.qqzygisk.hook.utils.HostTargetCache
import com.qm.qqzygisk.hook.utils.ShapeSelector
import com.v7878.dex.Opcode
import io.github.nightstars1.hookbridge.hook
import java.lang.reflect.Method
import java.lang.reflect.Modifier

object DefaultBubbleHooker : BaseHooker() {
    override val key = "default_bubble"
    override val name = "强制使用默认气泡"
    override val description = "将 QQ 聊天中的个性气泡显示为默认样式。切换后重启 QQ 可刷新已加载的消息。"

    private const val UTILS_PACKAGE = "com.tencent.mobileqq.aio.utils"
    private const val BUBBLE = "com.tencent.qqnt.kernel.nativeinterface.VASMsgBubble"

    // 气泡 ID 为空表示默认样式，挂件文字 ID 为 "0" 表示无挂件。
    private val defaultIds = mapOf("bubbleId" to "", "bubbleDiyTextId" to "0")

    override fun initOnce() {
        val lookups = HostTargetCache.resolve("qq-default-bubble-fields", appClassLoader) { cache ->
            val methods by lazy { findLookups() }
            defaultIds.map { (name, defaultId) ->
                cache.method(name) { methods.getValue(name) } to defaultId
            }
        }
        lookups.forEach { (method, defaultId) ->
            method.hook {
                before {
                    if (HookSettings.isEnabled(key, defaultEnabled)) result = defaultId
                }
            }
        }
    }

    private fun findLookups(): Map<String, Method> {
        val parameters = listOf("com.tencent.mobileqq.aio.msg.AIOMsgItem".toAppClass())
        // 同包还有其他 String(AIOMsgItem) 方法。同类中的两个查询按各自访问的协议字段区分。
        val matches = HostClassScanner.classesInPackage(UTILS_PACKAGE).asSequence()
            .filter { '$' !in it && it.substringBeforeLast('.') == UTILS_PACKAGE }
            .mapNotNull(HostClassScanner::load)
            .mapNotNull { type ->
                val methods = runCatching { type.declaredMethods }.getOrNull() ?: return@mapNotNull null
                val candidates = methods.filter {
                    !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) && !it.isBridge &&
                        ShapeSelector.matches(it, parameters, String::class.java)
                }
                if (candidates.size < defaultIds.size) return@mapNotNull null
                val code = QQMethodCode(type)
                val fields = candidates.associateWith { method ->
                    code.instanceFields(method, Opcode.IGET_OBJECT, Opcode.IGET)
                        .filter { it.declaringClass.name == BUBBLE }
                        .map { it.name }.toSet()
                }
                defaultIds.keys.associateWith { name ->
                    candidates.singleOrNull { name in fields.getValue(it) } ?: return@mapNotNull null
                }.takeIf { it.values.toSet().size == defaultIds.size }
            }.toList()
        return matches.singleOrNull() ?: error("默认气泡查询匹配到 ${matches.size} 个类，预期唯一")
    }
}
