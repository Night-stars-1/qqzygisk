package io.github.nightstars1.hookbridge

import com.highcapable.kavaref.resolver.base.MemberResolver
import java.lang.reflect.Executable

/** KavaRef 便捷扩展：调用方需自行依赖 `com.highcapable.kavaref:kavaref-core`。 */
infix fun MemberResolver<*, *>.hook(action: MemberHookCreator.() -> Unit) {
    (self as Executable).hook(action)
}

infix fun List<MemberResolver<*, *>>.hookAll(action: MemberHookCreator.() -> Unit) {
    forEach { it.hook(action) }
}
